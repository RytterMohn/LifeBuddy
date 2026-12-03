package dev.ondevice.gemma.phone

import kotlinx.coroutines.runBlocking
import kotlin.test.*

class LocalPhonePlannerTest {
    private val screen = ScreenSnapshot(
        id = "snap-local-1",
        packageName = "com.android.settings",
        capturedAt = 1L,
        fingerprint = "fp-1",
        nodes = listOf(
            ScreenNode("n0", "设置", contextHeader = true, depth = 0, region = "top"),
            ScreenNode("n1", clickable = true, depth = 1, region = "mid"),
            ScreenNode("n2", "蓝牙", clickTargetId = "n1", depth = 2, region = "mid"),
            ScreenNode("n3", "", editable = true, hint = "搜索设置", depth = 1, region = "top"),
            ScreenNode("n4", scrollable = true, depth = 0, region = "mid"),
        ),
        screenshotPath = "/tmp/shot_snap-local-1.jpg",
    )

    @Test fun `buildPrompt uses ChatML format with media marker only when vision is enabled`() {
        val input = PlannerInput("打开蓝牙", screen, mapOf("com.android.settings" to "设置"), emptyList())
        val withImage = LocalPhonePlanner.buildPrompt(input, includeImageMarker = true)
        assertContains(withImage, "<|im_start|>system")
        assertContains(withImage, LocalPhonePlanner.MEDIA_MARKER)
        assertContains(withImage, "Goal: 打开蓝牙")
        assertContains(withImage, "[n2] ->n1")

        val textOnly = LocalPhonePlanner.buildPrompt(input, includeImageMarker = false)
        assertFalse(LocalPhonePlanner.MEDIA_MARKER in textOnly)
    }

    @Test fun `parseAction strips think blocks, markdown fences, and resolves clickable parent`() {
        val raw = """
            <think>I see Bluetooth at n2, whose parent is n1.</think>
            ```json
            {"action": "TAP", "nodeId": "n2", "reason": "打开蓝牙"}
            ```
        """.trimIndent()
        val action = LocalPhonePlanner.parseAction(raw, screen)
        assertEquals(PhoneActionType.TAP, action.type)
        assertEquals("n1", action.nodeId, "Should auto-resolve clickTargetId n1 for non-clickable text node n2")
        assertEquals("snap-local-1", action.snapshotId)
        assertNull(PhonePolicy.validate(action, screen, setOf("com.android.settings")))
    }

    @Test fun `parseAction handles TYPE, SCROLL default scrollable node, and FINISH`() {
        val typed = LocalPhonePlanner.parseAction("""Here is the step: {"action":"phone_type","nodeId":"n3","text":"Wi-Fi","reason":"搜索"}""", screen)
        assertEquals(PhoneActionType.TYPE, typed.type)
        assertEquals("n3", typed.nodeId)
        assertEquals("Wi-Fi", typed.text)

        val scrolled = LocalPhonePlanner.parseAction("""{"action":"scroll","direction":"up","reason":"向上翻"}""", screen)
        assertEquals(PhoneActionType.SCROLL, scrolled.type)
        assertEquals("n4", scrolled.nodeId)
        assertEquals("backward", scrolled.direction)

        val finished = LocalPhonePlanner.parseAction("""{"type":"finish","evidence":"蓝牙","reason":"已找到蓝牙"}""", screen)
        assertEquals(PhoneActionType.FINISH, finished.type)
        assertEquals("蓝牙", finished.evidence)
        assertNull(PhonePolicy.validate(finished, screen, setOf("com.android.settings")))
    }

    @Test fun `local planner runs end to end inside PhoneRunner with screenshot passed to completion`() = runBlocking<Unit> {
        var seenImages: List<String> = emptyList()
        var step = 0
        val planner = LocalPhonePlanner(
            complete = { _, images ->
                seenImages = images
                if (step++ == 0) """{"action":"TAP","nodeId":"n2","reason":"点蓝牙"}"""
                else """{"action":"FINISH","evidence":"蓝牙已开启","reason":"完成"}"""
            },
            useVision = true,
        )
        var current = screen
        val driver = object : PhoneDriver {
            override suspend fun observe(allowed: Set<String>) = current
            override suspend fun execute(action: PhoneAction, screen: ScreenSnapshot): Boolean {
                current = screen.copy(id = "snap-2", fingerprint = "fp-2", nodes = screen.nodes + ScreenNode("n5", "蓝牙已开启"))
                return true
            }
            override suspend fun awaitChange() = Unit
        }
        val runs = mutableListOf<PhoneRun>()
        PhoneRunner(planner, driver, { _, _ -> true }, runs::add, confirmEveryAction = false)
            .run("打开蓝牙", mapOf("com.android.settings" to "设置"))

        assertEquals(listOf("/tmp/shot_snap-local-1.jpg"), seenImages)
        assertEquals(RunStatus.COMPLETED, runs.last().status)
    }

    @Test fun `invalid output throws PhonePlanningException for safe replan`() {
        assertFailsWith<PhonePlanningException> { LocalPhonePlanner.parseAction("I don't know", screen) }
        assertFailsWith<PhonePlanningException> { LocalPhonePlanner.parseAction("""{"action":"HACK","reason":"nope"}""", screen) }
    }

    private val qqChat = ScreenSnapshot(
        id = "qq-1", packageName = "com.tencent.mobileqq", capturedAt = 2L, fingerprint = "fp-qq",
        nodes = listOf(
            ScreenNode("n0", "Rytter", contextHeader = true),
            ScreenNode("n1", "你好", editable = true, clickable = true),
            ScreenNode("n2", "发送", clickable = true),
        ),
    )

    @Test fun `PREPARE_MESSAGE infers QQ package and passes policy`() {
        val action = LocalPhonePlanner.parseAction(
            """{"action":"PREPARE_MESSAGE","channel":"qq","recipient":"Rytter","body":"你好","reason":"整理消息"}""", screen,
        )
        assertEquals(PhoneActionType.PREPARE_MESSAGE, action.type)
        assertEquals("com.tencent.mobileqq", action.packageName)
        assertEquals("Rytter", action.recipient)
        assertEquals("你好", action.text)
        assertFalse(action.draftOnly)
        assertNull(PhonePolicy.validate(action, screen, setOf("com.android.settings", "com.tencent.mobileqq")))
    }

    @Test fun `SEND_MESSAGE auto fills recipient and input nodes and passes MessagePolicy`() {
        val request = MessageRequest("qq", "com.tencent.mobileqq", "Rytter", "你好", draftOnly = false)
        val send = LocalPhonePlanner.parseAction("""{"action":"SEND_MESSAGE","nodeId":"n2","reason":"发送"}""", qqChat, request)
        assertEquals(PhoneActionType.SEND_MESSAGE, send.type)
        assertEquals("n2", send.nodeId)
        assertEquals("n0", send.recipientNodeId)
        assertEquals("n1", send.inputNodeId)
        assertNull(MessagePolicy.validateSend(send, qqChat, request, emptyList()))
    }

    @Test fun `short follow-up reuses previous goal and never opens LifeBuddy itself`() {
        val apps = mapOf("com.tencent.mobileqq" to "QQ", "dev.ondevice.gemma.app" to "LifeBuddy 练习页面")
        val prev = PhoneTurn("e1", "用QQ给Rytter发送你好", RunStatus.PAUSED, "页面已变化")
        val input = PlannerInput("再来一次", screen, apps, emptyList(), previousTurns = listOf(prev))
        val prompt = LocalPhonePlanner.buildPrompt(input)
        assertContains(prompt, "Goal: 用QQ给Rytter发送你好（用户补充：再来一次）")
        assertContains(prompt, "QQ=com.tencent.mobileqq")
        assertFalse("dev.ondevice.gemma.app" in prompt, "LifeBuddy itself must not be offered as a target app")
        assertContains(prompt, "FIRST action must be PREPARE_MESSAGE")

        val openSelf = PhoneAction(screen.id, PhoneActionType.OPEN_APP, "Open app", packageName = "dev.ondevice.gemma.app")
        assertFailsWith<PhonePlanningException> { LocalPhonePlanner.guardAction(openSelf, input) }
    }

    @Test fun `prompt advertises message actions and prepared request`() {
        val request = MessageRequest("qq", "com.tencent.mobileqq", "Rytter", "你好", draftOnly = false)
        val prompt = LocalPhonePlanner.buildPrompt(
            PlannerInput("用QQ给Rytter发你好", qqChat, mapOf("com.tencent.mobileqq" to "QQ"), emptyList(), messageRequest = request),
        )
        assertContains(prompt, "PREPARE_MESSAGE")
        assertContains(prompt, "SEND_MESSAGE")
        assertContains(prompt, "MessagePrepared: channel=qq")
        assertTrue(prompt.endsWith("<|im_start|>assistant\n<think>\n\n</think>\n\n"))
    }

    @Test fun `guardAction repairs incomplete 4B PREPARE_MESSAGE JSON from user goal`() {
        val apps = mapOf("com.tencent.mobileqq" to "QQ", "dev.ondevice.gemma.app" to "LifeBuddy 练习页面")
        val input = PlannerInput("用QQ给Rytter发送 你好", screen.copy(packageName = "dev.ondevice.gemma.app"), apps, emptyList())
        val raw4b = """{"type":"PREPARE_MESSAGE","reason":"执行 PREPARE_MESSAGE","text":"你好","channel":"app","draftOnly":false}"""
        val parsed = LocalPhonePlanner.parseAction(raw4b, input.screen)
        val guarded = LocalPhonePlanner.guardAction(parsed, input)
        assertEquals(PhoneActionType.PREPARE_MESSAGE, guarded.type)
        assertEquals("qq", guarded.channel)
        assertEquals("com.tencent.mobileqq", guarded.packageName)
        assertEquals("Rytter", guarded.recipient)
        assertEquals("你好", guarded.text)
        assertFalse(guarded.draftOnly)
        assertNull(PhonePolicy.validate(guarded, input.screen, apps.keys))
    }

    @Test fun `goal without message body asks user first then resumes step by step on reply`() = runBlocking<Unit> {
        val apps = mapOf("com.tencent.mobileqq" to "QQ", "dev.ondevice.gemma.app" to "LifeBuddy 练习页面")
        val controlScreen = ScreenSnapshot("ctrl-1", "dev.ondevice.gemma.app", 1L, "fp-ctrl", emptyList())
        val qqWrongGroup = ScreenSnapshot(
            id = "qq-group", packageName = "com.tencent.mobileqq", capturedAt = 2L, fingerprint = "fp-grp",
            nodes = listOf(
                ScreenNode("n1", description = "返回消息未读1", resourceId = "com.tencent.mobileqq:id/ivTitleBtnLeft", clickable = true, contextHeader = true, region = "top"),
                ScreenNode("n3", text = "vivo2027届校招offer群", resourceId = "com.tencent.mobileqq:id/2rl", clickable = true, contextHeader = true, region = "top"),
                ScreenNode("n9", text = "", resourceId = "com.tencent.mobileqq:id/input", clickable = true, editable = true, region = "bottom"),
            ),
        )
        val qqMainList = ScreenSnapshot(
            id = "qq-list-1", packageName = "com.tencent.mobileqq", capturedAt = 3L, fingerprint = "fp-list-1",
            nodes = listOf(
                ScreenNode("n2", description = "搜索", resourceId = "com.tencent.mobileqq:id/yxh", clickable = true, contextHeader = true, region = "top"),
                ScreenNode("n4", description = "Rytter, ,2911650586,上午11:12,置顶聊天", resourceId = "com.tencent.mobileqq:id/aua", clickable = true, contextHeader = true, region = "top"),
                ScreenNode("n8", description = "群聊, ,20122条未读", resourceId = "com.tencent.mobileqq:id/aua", clickable = true, region = "mid"),
                ScreenNode("n63", resourceId = "com.tencent.mobileqq:id/w_i", clickable = true, contextHeader = true, region = "top"),
                ScreenNode("n64", text = "Rytter", resourceId = "com.tencent.mobileqq:id/3cr", clickTargetId = "n63", contextHeader = true, region = "top"),
            ),
        )
        val qqRytterEmpty = ScreenSnapshot(
            id = "qq-rytter-0", packageName = "com.tencent.mobileqq", capturedAt = 4L, fingerprint = "fp-ryt-0",
            nodes = listOf(
                ScreenNode("n3", text = "Rytter", resourceId = "com.tencent.mobileqq:id/2rl", clickable = true, contextHeader = true, region = "top"),
                ScreenNode("n9", text = "", resourceId = "com.tencent.mobileqq:id/input", clickable = true, editable = true, region = "bottom"),
            ),
        )
        val qqRytterTyped = ScreenSnapshot(
            id = "qq-rytter-1", packageName = "com.tencent.mobileqq", capturedAt = 5L, fingerprint = "fp-ryt-1",
            nodes = listOf(
                ScreenNode("n3", text = "Rytter", resourceId = "com.tencent.mobileqq:id/2rl", clickable = true, contextHeader = true, region = "top"),
                ScreenNode("n9", text = "你好", resourceId = "com.tencent.mobileqq:id/input", clickable = true, editable = true, region = "bottom"),
                ScreenNode("n11", text = "发送", resourceId = "com.tencent.mobileqq:id/fun_btn", clickable = true, region = "bottom"),
            ),
        )
        val qqRytterSent = ScreenSnapshot(
            id = "qq-rytter-2", packageName = "com.tencent.mobileqq", capturedAt = 6L, fingerprint = "fp-ryt-2",
            nodes = listOf(
                ScreenNode("n3", text = "Rytter", resourceId = "com.tencent.mobileqq:id/2rl", clickable = true, contextHeader = true, region = "top"),
                ScreenNode("n9", text = "", resourceId = "com.tencent.mobileqq:id/input", clickable = true, editable = true, region = "bottom"),
                ScreenNode("n18", text = "你好", resourceId = "com.tencent.mobileqq:id/mjd", region = "mid"),
            ),
        )

        // Reject tapping own top-left QQ profile bar (n64 -> n63), and force OPEN_APP to stay on messageRequest.packageName
        val bothApps = apps + ("com.tencent.mm" to "微信")
        val reqLower = MessageRequest("qq", "com.tencent.mobileqq", "rytter", "你好", false)
        val wrongSelfTap = LocalPhonePlanner.parseAction("""{"action":"TAP","nodeId":"n64","reason":"点Rytter"}""", qqMainList)
        assertFailsWith<PhonePlanningException> {
            LocalPhonePlanner.guardAction(wrongSelfTap, PlannerInput("用qq给rytter发送 你好", qqMainList, bothApps, emptyList(), messageRequest = reqLower))
        }
        val wrongWeChatOpen = LocalPhonePlanner.parseAction("""{"action":"OPEN_APP","packageName":"com.tencent.mm","reason":"打开应用"}""", controlScreen)
        val correctedOpen = LocalPhonePlanner.guardAction(wrongWeChatOpen, PlannerInput("用QQ给Rytter发送 你好", controlScreen, bothApps, emptyList(), messageRequest = reqLower))
        assertEquals("com.tencent.mobileqq", correctedOpen.packageName)

        var currentScreen = controlScreen
        var mainListObservations = 0
        val planner = LocalPhonePlanner(
            complete = { _, _ -> error("Unambiguous QQ screens should be handled reactively without risking LLM app-switch hallucinations") },
            useVision = false,
        )
        val driver = object : PhoneDriver {
            override suspend fun observe(allowed: Set<String>): ScreenSnapshot {
                if (currentScreen.id == "qq-list-1") mainListObservations++
                return currentScreen
            }
            override suspend fun awaitChange() = Unit
            override suspend fun execute(action: PhoneAction, screen: ScreenSnapshot): Boolean {
                currentScreen = when (action.type) {
                    PhoneActionType.OPEN_APP -> {
                        assertEquals("com.tencent.mobileqq", action.packageName)
                        qqWrongGroup
                    }
                    PhoneActionType.BACK -> qqMainList
                    PhoneActionType.TAP -> when (action.nodeId) {
                        "n1" -> qqMainList
                        "n4" -> qqRytterEmpty
                        else -> error("Unexpected TAP ${action.nodeId}")
                    }
                    PhoneActionType.TYPE -> qqRytterTyped
                    PhoneActionType.SEND_MESSAGE -> qqRytterSent
                    else -> error("Unexpected action ${action.type}")
                }
                return true
            }
        }

        // Phase 1: User enters "用qq给rytter发送消息" (missing body) -> pauses immediately with ASK_USER
        val firstStates = mutableListOf<PhoneRun>()
        PhoneRunner(planner, driver, { _, _ -> true }, firstStates::add, confirmEveryAction = false)
            .run("用qq给rytter发送消息", bothApps)
        val pausedForBody = firstStates.last()
        assertEquals(RunStatus.PAUSED, pausedForBody.status)
        assertEquals(PhoneActionType.ASK_USER, pausedForBody.steps.single().action.type)
        assertContains(pausedForBody.message, "rytter")
        assertTrue(pausedForBody.canContinueWithReply())

        // Phase 2: User replies "你好" -> resumes step-by-step across real QQ screens and verifies lowercase rytter == Rytter
        val resumedStates = mutableListOf<PhoneRun>()
        PhoneRunner(planner, driver, { _, _ -> true }, resumedStates::add, confirmEveryAction = false)
            .run("你好", bothApps, resume = pausedForBody)
        val finished = resumedStates.last()
        assertEquals(RunStatus.COMPLETED, finished.status)
        assertEquals(MessageOutcome.VERIFIED, finished.messageOutcome)
        assertTrue(mainListObservations >= 1)
    }

    @Test fun `background ticker rebinds safely when LLM searches non-visible contact and locked screen asks user`() = runBlocking<Unit> {
        val apps = mapOf("com.tencent.mobileqq" to "QQ", "com.tencent.mm" to "微信")
        val qqNoRytter = ScreenSnapshot(
            id = "qq-search-0", packageName = "com.tencent.mobileqq", capturedAt = 1L, fingerprint = "fp-s0",
            nodes = listOf(
                ScreenNode("n2", description = "搜索", resourceId = "com.tencent.mobileqq:id/yxh", clickable = true, contextHeader = true, region = "top"),
                ScreenNode("n8", description = "群聊, ,20122条未读", resourceId = "com.tencent.mobileqq:id/aua", clickable = true, region = "mid"),
            ),
        )
        var current = qqNoRytter
        var tappedSearch = false
        val planner = LocalPhonePlanner(
            complete = { _, _ ->
                // Background group unread count ticks during LLM inference while n2 ("搜索") stays identical!
                current = qqNoRytter.copy(
                    id = "qq-search-ticked",
                    fingerprint = "fp-s1",
                    nodes = qqNoRytter.nodes.map { if (it.id == "n8") it.copy(description = "群聊, ,20125条未读") else it },
                )
                """{"action":"TAP","nodeId":"n2","reason":"点击搜索"}"""
            },
            useVision = false,
        )
        val driver = object : PhoneDriver {
            override suspend fun observe(allowed: Set<String>) = current
            override suspend fun awaitChange() = Unit
            override suspend fun execute(action: PhoneAction, screen: ScreenSnapshot): Boolean {
                if (action.type == PhoneActionType.TAP && action.nodeId == "n2") {
                    tappedSearch = true
                    current = ScreenSnapshot("qq-locked", "com.tencent.mm", 2L, "fp-lock", emptyList())
                }
                return true
            }
        }
        val states = mutableListOf<PhoneRun>()
        PhoneRunner(planner, driver, { _, _ -> true }, states::add, confirmEveryAction = false)
            .run("用QQ给小王发送 你好", apps)
        assertTrue(tappedSearch, "TAP on unchanged search node n2 should succeed despite background unread ticker")
        assertEquals(RunStatus.PAUSED, states.last().status)
        assertEquals(PhoneActionType.ASK_USER, states.last().steps.last().action.type)
    }
}
