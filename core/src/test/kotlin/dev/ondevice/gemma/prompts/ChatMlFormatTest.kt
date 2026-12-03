package dev.ondevice.gemma.prompts

import dev.ondevice.gemma.llm.ChatMessage
import dev.ondevice.gemma.llm.Role
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChatMlFormatTest {

    @Test
    fun `纯文本多轮对话生成标准 ChatML 提示词`() {
        val history = listOf(
            ChatMessage(Role.USER, "你好"),
            ChatMessage(Role.MODEL, "你好，有什么可以帮你？"),
            ChatMessage(Role.USER, "总结一下端侧推理的优点"),
        )
        val prompt = ChatMlFormat.buildPrompt("系统提示", history, hasCurrentImage = false)
        assertTrue(prompt.startsWith("<|im_start|>system\n系统提示<|im_end|>\n"), prompt)
        assertTrue(prompt.contains("<|im_start|>user\n你好<|im_end|>\n"), prompt)
        assertTrue(prompt.contains("<|im_start|>assistant\n<think>\n\n</think>\n\n你好，有什么可以帮你？<|im_end|>\n"), prompt)
        assertTrue(prompt.endsWith("<|im_start|>user\n总结一下端侧推理的优点<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n"), prompt)
        assertFalse(prompt.contains(ChatMlFormat.MEDIA_MARKER), "纯文本模式不应包含媒体标记")
    }

    @Test
    fun `多模态模式仅在最后一条用户消息注入单个媒体标记并清理旧标记`() {
        val history = listOf(
            ChatMessage(Role.USER, "上一张图 <__media__> 是什么？"),
            ChatMessage(Role.MODEL, "是一只猫"),
            ChatMessage(Role.USER, "这张图里有什么？<__media__>"),
        )
        val prompt = ChatMlFormat.buildPrompt("系统提示", history, hasCurrentImage = true, disableThinking = false)
        val markerCount = prompt.split(ChatMlFormat.MEDIA_MARKER).size - 1
        assertEquals(1, markerCount, "prompt 中必须且只能有 1 个 <__media__> 标记：\n$prompt")
        assertTrue(
            prompt.endsWith("<|im_start|>user\n<__media__>\n这张图里有什么？<|im_end|>\n<|im_start|>assistant\n"),
            prompt,
        )
    }

    @Test
    fun `历史消息超限时自动截断保留最近轮次`() {
        val history = (1..20).map { i ->
            ChatMessage(if (i % 2 == 1) Role.USER else Role.MODEL, "msg-$i")
        }
        val prompt = ChatMlFormat.buildPrompt("sys", history, maxHistoryMessages = 4)
        assertFalse(prompt.contains("msg-1<|im_end|>"))
        assertTrue(prompt.contains("msg-17"))
        assertTrue(prompt.contains("msg-20"))
    }

    @Test
    fun `cleanOutput 移除特殊终止符并折叠思维链`() {
        assertEquals(
            "这是一杯拿铁咖啡。",
            ChatMlFormat.cleanOutput("<think>\n先观察图片里的拉花...\n</think>\n这是一杯拿铁咖啡。<|im_end|>"),
        )
        assertEquals(
            "仅包含思考内容时保留正文",
            ChatMlFormat.cleanOutput("<think>仅包含思考内容时保留正文</think><|endoftext|>"),
        )
    }

    @Test
    fun `modelUsesEmptyThink 区分 4_x 与 4B 纯 ChatML 模板`() {
        assertTrue(ChatMlFormat.modelUsesEmptyThink("MiniCPM-V-4_7-1B-Q4_K_M.gguf"))
        assertTrue(ChatMlFormat.modelUsesEmptyThink("/sdcard/models/MiniCPM-V-4_6-Q4_0.gguf"))
        assertTrue(ChatMlFormat.modelUsesEmptyThink("MiniCPM-V-4_5-Q4_0.gguf"))
        assertFalse(ChatMlFormat.modelUsesEmptyThink("MiniCPM-V-4-Q4_0.gguf"))
        assertFalse(ChatMlFormat.modelUsesEmptyThink("MiniCPM-V-4_7-1B-Q4_K_M-thinking.gguf"))
    }
}
