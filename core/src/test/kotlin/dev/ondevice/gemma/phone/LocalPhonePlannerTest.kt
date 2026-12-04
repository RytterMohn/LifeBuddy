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

    @Test fun `buildPrompt preserves static prefix across steps for KV-cache reuse and injects bundled skill`() {
        val apps = mapOf("com.tencent.mobileqq" to "QQ", "com.tencent.mm" to "微信")
        val step1Input = PlannerInput("用QQ给Rytter发送 你好", screen.copy(packageName = "dev.ondevice.gemma.app", nodes = emptyList()), apps, emptyList())
        val step2Input = step1Input.copy(
            screen = screen.copy(id = "snap-2", packageName = "com.tencent.mobileqq"),
            messageRequest = MessageRequest("app", "com.tencent.mobileqq", "Rytter", "你好", false),
        )
        val p1 = LocalPhonePlanner.buildPrompt(step1Input, includeImageMarker = false, emptyThinkSuffix = false)
        val p2 = LocalPhonePlanner.buildPrompt(step2Input, includeImageMarker = false, emptyThinkSuffix = false)

        val sharedPrefixMarker = "AllowedApps: QQ=com.tencent.mobileqq, 微信=com.tencent.mm"
        assertContains(p1, sharedPrefixMarker)
        assertContains(p2, sharedPrefixMarker)
        val prefixEnd1 = p1.indexOf(sharedPrefixMarker) + sharedPrefixMarker.length
        val prefixEnd2 = p2.indexOf(sharedPrefixMarker) + sharedPrefixMarker.length
        assertEquals(p1.substring(0, prefixEnd1), p2.substring(0, prefixEnd2), "Static prefix must stay identical across steps for C++ KV-cache reuse")
        assertContains(p2, "AppSkill:")
        assertContains(p2, "MessagePrepared: channel=app packageName=com.tencent.mobileqq")
    }

    @Test fun `distillScreen prunes unlabeled containers and parent-duplicated child text generically`() {
        val denseNodes = mutableListOf<ScreenNode>()
        // Empty wrapper + duplicate children under clickable list row
        denseNodes += ScreenNode("n0", clickable = true, bounds = "[0,0,1200,2670]", region = "mid")
        denseNodes += ScreenNode("n1", scrollable = true, clickTargetId = "n0", region = "mid")
        denseNodes += ScreenNode("n2", description = "搜索", clickable = true, contextHeader = true, region = "top")
        denseNodes += ScreenNode("n3", clickable = true, resourceId = "com.example:id/o_a", region = "top")
        denseNodes += ScreenNode("n4", description = "Rytter, 2911650586, 置顶聊天", clickable = true, region = "top")
        denseNodes += ScreenNode("n5", clickable = true, resourceId = "com.example:id/a2o", region = "top")
        denseNodes += ScreenNode("n6", text = "2911650586", clickTargetId = "n4", region = "top")
        // Add extra rows so screen exceeds 20 nodes (denseScreen = true)
        for (i in 7..26) {
            denseNodes += ScreenNode("n$i", text = "条目$i", clickable = true, region = "mid")
        }
        // Unlabeled clickable container whose child holds its label
        denseNodes += ScreenNode("n27", clickable = true, region = "bottom")
        denseNodes += ScreenNode("n28", text = "联系人", clickTargetId = "n27", region = "bottom")

        val distilled = LocalPhonePlanner.distillScreen(ScreenSnapshot("dense", "com.example", 1L, "fp", denseNodes))
        assertFalse("[n0]" in distilled, "Empty unlabeled wrapper should be pruned")
        assertFalse("[n3]" in distilled, "Empty row wrapper should be pruned")
        assertFalse("[n5]" in distilled, "Empty avatar button should be pruned")
        assertFalse("[n6]" in distilled, "Child text already in parent desc should be pruned")
        assertFalse("o_a" in distilled, "Obfuscated short resource IDs should be omitted")
        assertContains(distilled, "[n2] click hdr top desc=\"搜索\"")
        assertContains(distilled, "[n4] click top desc=\"Rytter, 2911650586, 置顶聊天\"")
        assertContains(distilled, "[n27] click bottom label=\"联系人\"")
    }

    @Test fun `hasCompleteJsonAction ignores incomplete think blocks and triggers on first balanced object`() {
        assertFalse(LocalPhonePlanner.hasCompleteJsonAction("<think>considering {\"action\":\"TAP\"}"))
        assertFalse(LocalPhonePlanner.hasCompleteJsonAction("{\"action\":\"TAP\",\"nodeId\":"))
        assertTrue(LocalPhonePlanner.hasCompleteJsonAction("<think>ok</think>\n{\"action\":\"TAP\",\"nodeId\":\"n2\",\"reason\":\"点\"}"))
        assertTrue(LocalPhonePlanner.hasCompleteJsonAction("{\"action\":\"BACK\",\"reason\":\"返回\"}"))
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

    @Test fun `guardAction resolves app labels generically and converts policy errors into self-correcting feedback`() {
        val apps = mapOf(
            "com.tencent.mobileqq" to "QQ",
            "com.tencent.mm" to "微信",
            "dev.ondevice.gemma.app" to "LifeBuddy 练习页面",
        )
        val input = PlannerInput("用QQ给Rytter发送 你好", screen.copy(packageName = "dev.ondevice.gemma.app"), apps, emptyList())

        // Display label "QQ" resolves to package ID from allowedApps generically
        val prepByLabel = LocalPhonePlanner.parseAction(
            """{"action":"PREPARE_MESSAGE","app":"QQ","recipient":"Rytter","body":"你好","draftOnly":false}""",
            input.screen,
        )
        val guardedPrep = LocalPhonePlanner.guardAction(prepByLabel, input)
        assertEquals("com.tencent.mobileqq", guardedPrep.packageName)
        assertNull(PhonePolicy.validate(guardedPrep, input.screen, apps.keys))

        // Self-app launch is rejected unless goal asks for practice
        val openSelf = PhoneAction(input.screen.id, PhoneActionType.OPEN_APP, "打开应用", packageName = "dev.ondevice.gemma.app")
        assertFailsWith<PhonePlanningException> { LocalPhonePlanner.guardAction(openSelf, input) }

        // Opening wrong messaging app when messageRequest targets QQ triggers ReAct feedback instead of executing
        val req = MessageRequest("app", "com.tencent.mobileqq", "Rytter", "你好", false)
        val wrongOpen = PhoneAction(input.screen.id, PhoneActionType.OPEN_APP, "打开微信", packageName = "com.tencent.mm")
        val err = assertFailsWith<PhonePlanningException> { LocalPhonePlanner.guardAction(wrongOpen, input.copy(messageRequest = req)) }
        assertContains(err.message.orEmpty(), "com.tencent.mobileqq")
    }

    @Test fun `local planner runs 100 percent LLM-driven end to end with ReAct self-correction and background ticker rebinding`() = runBlocking<Unit> {
        val apps = mapOf("com.tencent.mobileqq" to "QQ", "com.tencent.mm" to "微信", "dev.ondevice.gemma.app" to "LifeBuddy 练习页面")
        val control = ScreenSnapshot("s0", "dev.ondevice.gemma.app", 1L, "fp0", emptyList())
        val listPage = ScreenSnapshot(
            id = "s1", packageName = "com.tencent.mobileqq", capturedAt = 2L, fingerprint = "fp1",
            nodes = listOf(
                ScreenNode("n2", description = "搜索", clickable = true, contextHeader = true, region = "top"),
                ScreenNode("n4", description = "Rytter, ,2911650586,置顶聊天", clickable = true, region = "top"),
                ScreenNode("n8", description = "群聊, ,20122条未读", clickable = true, region = "mid"),
            ),
        )
        val chatEmpty = ScreenSnapshot(
            id = "s2", packageName = "com.tencent.mobileqq", capturedAt = 3L, fingerprint = "fp2",
            nodes = listOf(
                ScreenNode("n3", text = "Rytter", clickable = true, contextHeader = true, region = "top"),
                ScreenNode("n9", text = "", clickable = true, editable = true, region = "bottom"),
            ),
        )
        val chatTyped = chatEmpty.copy(
            id = "s3", fingerprint = "fp3",
            nodes = chatEmpty.nodes.map { if (it.id == "n9") it.copy(text = "你好") else it } +
                ScreenNode("n11", text = "发送", clickable = true, region = "bottom"),
        )
        val chatSent = chatEmpty.copy(
            id = "s4", fingerprint = "fp4",
            nodes = chatEmpty.nodes + ScreenNode("n18", text = "你好", region = "mid"),
        )

        var current = control
        var llmCalls = 0
        val planner = LocalPhonePlanner(
            complete = { prompt, _ ->
                llmCalls++
                when (llmCalls) {
                    // Step 1: Model forgets recipient -> policy feedback -> self-corrects on call 2!
                    1 -> """{"action":"PREPARE_MESSAGE","packageName":"com.tencent.mobileqq","body":"你好","draftOnly":false}"""
                    2 -> {
                        assertContains(prompt, "Feedback:")
                        """{"action":"PREPARE_MESSAGE","channel":"app","packageName":"com.tencent.mobileqq","recipient":"rytter","body":"你好","draftOnly":false,"reason":"准备消息"}"""
                    }
                    3 -> """{"action":"OPEN_APP","packageName":"com.tencent.mobileqq","reason":"打开QQ"}"""
                    4 -> {
                        // Simulate unrelated background group chat unread tick during LLM planning
                        current = listPage.copy(
                            id = "s1-ticked", fingerprint = "fp1-ticked",
                            nodes = listPage.nodes.map { if (it.id == "n8") it.copy(description = "群聊, ,20125条未读") else it },
                        )
                        """{"action":"TAP","nodeId":"n4","reason":"进入 Rytter 会话"}"""
                    }
                    5 -> """{"action":"TYPE","nodeId":"n9","text":"你好","reason":"输入正文"}"""
                    // Model tries TAP on Send button -> policy feedback -> self-corrects to SEND_MESSAGE!
                    6 -> """{"action":"TAP","nodeId":"n11","reason":"点发送"}"""
                    7 -> {
                        assertContains(prompt, "SEND_MESSAGE")
                        """{"action":"SEND_MESSAGE","nodeId":"n11","recipientNodeId":"n3","inputNodeId":"n9","reason":"确认发送"}"""
                    }
                    else -> error("Unexpected LLM call #$llmCalls")
                }
            },
            useVision = false,
            emptyThinkSuffix = false,
        )
        val driver = object : PhoneDriver {
            override suspend fun observe(allowed: Set<String>) = current
            override suspend fun awaitChange() = Unit
            override suspend fun execute(action: PhoneAction, screen: ScreenSnapshot): Boolean {
                current = when (action.type) {
                    PhoneActionType.OPEN_APP -> listPage
                    PhoneActionType.TAP -> chatEmpty
                    PhoneActionType.TYPE -> chatTyped
                    PhoneActionType.SEND_MESSAGE -> chatSent
                    else -> error("Unexpected action ${action.type}")
                }
                return true
            }
        }
        val runs = mutableListOf<PhoneRun>()
        PhoneRunner(planner, driver, { _, _ -> true }, runs::add, confirmEveryAction = false)
            .run("用qq给rytter发送 你好", apps)

        assertEquals(7, llmCalls, "Every step and self-correction must be driven by the LLM")
        assertEquals(RunStatus.COMPLETED, runs.last().status)
        assertEquals(MessageOutcome.VERIFIED, runs.last().messageOutcome)
    }

    @Test fun `invalid output throws PhonePlanningException for safe replan`() {
        assertFailsWith<PhonePlanningException> { LocalPhonePlanner.parseAction("I don't know", screen) }
        assertFailsWith<PhonePlanningException> { LocalPhonePlanner.parseAction("""{"action":"HACK","reason":"nope"}""", screen) }
    }

    @Test fun `SEND_MESSAGE auto fills recipient and input nodes and passes MessagePolicy`() {
        val qqChat = ScreenSnapshot(
            id = "qq-1", packageName = "com.tencent.mobileqq", capturedAt = 2L, fingerprint = "fp-qq",
            nodes = listOf(
                ScreenNode("n0", "Rytter", contextHeader = true),
                ScreenNode("n1", "你好", editable = true, clickable = true),
                ScreenNode("n2", "发送", clickable = true),
            ),
        )
        val request = MessageRequest("app", "com.tencent.mobileqq", "rytter", "你好", draftOnly = false)
        val send = LocalPhonePlanner.parseAction("""{"action":"SEND_MESSAGE","nodeId":"n2","reason":"发送"}""", qqChat, request)
        assertEquals(PhoneActionType.SEND_MESSAGE, send.type)
        assertEquals("n2", send.nodeId)
        assertEquals("n0", send.recipientNodeId)
        assertEquals("n1", send.inputNodeId)
        assertNull(MessagePolicy.validateSend(send, qqChat, request, emptyList()))
    }

    @Test fun `parseAction grounds native MiniCPM-V POINT coordinates onto clickable accessibility node`() {
        val boundedScreen = ScreenSnapshot(
            id = "s-pts", packageName = "com.example", capturedAt = 1L, fingerprint = "fp-pts",
            nodes = listOf(
                ScreenNode("n0", clickable = true, bounds = "[0,0,1200,2670]"),
                ScreenNode("n2", description = "搜索", clickable = true, bounds = "[0,285,1200,465]"),
                ScreenNode("n4", description = "Rytter, 置顶聊天", clickable = true, bounds = "[0,465,1200,681]"),
            ),
        )
        // Normalized (500, 215) -> (600px, 574px), right inside n4 [0,465,1200,681]
        val fromStr = LocalPhonePlanner.parseAction("""{"POINT":" 500 215 "}""", boundedScreen)
        assertEquals(PhoneActionType.TAP, fromStr.type)
        assertEquals("n4", fromStr.nodeId)
        assertNull(PhonePolicy.validate(fromStr, boundedScreen, setOf("com.example")))

        val fromArr = LocalPhonePlanner.parseAction("""{"POINT":[500, 140]}""", boundedScreen)
        assertEquals("n2", fromArr.nodeId)
    }
}
