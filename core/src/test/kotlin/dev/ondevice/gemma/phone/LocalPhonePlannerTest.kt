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
}
