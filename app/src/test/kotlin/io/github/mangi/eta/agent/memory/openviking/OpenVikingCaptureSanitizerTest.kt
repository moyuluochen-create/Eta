package io.github.mangi.eta.agent.memory.openviking

import org.junit.Assert.*
import org.junit.Test
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent

class OpenVikingCaptureSanitizerTest {
    @Test fun stripsEveryInjectedBlockBeforeApplyingBudgets() {
        for (tag in listOf("remote_memory", "memory_core", "memory_headings", "openviking-context", "relevant-memories", "screen_context", "assistant_screen_context", "tool_result", "tool_output")) {
            assertEquals("I prefer Kotlin", OpenVikingCaptureSanitizer.clean("I prefer Kotlin\n<$tag source=\"fixture\">private tool data</$tag>"))
            assertNull(OpenVikingCaptureSanitizer.clean("I prefer Kotlin\n<$tag>unfinished"))
        }
        assertEquals("I prefer Kotlin", OpenVikingCaptureSanitizer.clean("I prefer Kotlin\n以下是系统在本次助理唤醒时提供的屏幕与应用数据，供理解用户指代；secret"))
        assertNull(OpenVikingCaptureSanitizer.clean("<remote_memory>unfinished data"))
    }
    @Test fun nestedToolResultsCannotLeakTheirTailIntoCapturedText() {
        val block = "<tool_result><tool_result>private</tool_result>private tail</TOOL_RESULT>"
        assertEquals("I prefer Kotlin", OpenVikingCaptureSanitizer.clean("I prefer ${block}Kotlin"))
        assertNull(OpenVikingCaptureSanitizer.clean("I prefer Kotlin <tool_result><remote_memory>private</tool_result>"))
        assertNull(OpenVikingCaptureSanitizer.clean("I prefer Kotlin <remote_memory>private</remote_memory<tool_output>"))
    }

    @Test fun removesSecretsAndPrivateKeysWithoutDependingOnCurrentCredential() {
        val clean = OpenVikingCaptureSanitizer.clean("My preference is Kotlin\nAuthorization: Bearer fixture-token\napi_key=fixture-secret\npassword=fixture-password\nsk-12345678901234567890\ncurrent-credential", "current-credential")!!
        for (secret in listOf("fixture-token", "fixture-secret", "fixture-password", "sk-12345678901234567890", "current-credential")) assertFalse(clean.contains(secret))
        val privateKey = "Durable fact\n-----BEGIN PRIVATE KEY-----\nprivate\n-----END PRIVATE KEY-----"
        assertFalse(OpenVikingCaptureSanitizer.clean(privateKey)!!.contains("\nprivate\n"))
    }
    @Test fun taintedAssistantSpansAreDroppedRatherThanPartiallyRedacted() {
        assertNull(OpenVikingCaptureSanitizer.clean("A fluent paraphrase of a sensitive tool result", assistant = true, tainted = true))
        assertEquals("I prefer Kotlin", OpenVikingCaptureSanitizer.clean("I prefer Kotlin", assistant = true))
    }
    @Test fun removesCredentialUrisCookiesAndStandaloneProviderTokensAndRejectsPartialPrivateKeys() {
        val clean = OpenVikingCaptureSanitizer.clean("I prefer Kotlin\nhttps://user:private-pass@example.invalid/path\nCookie: session=private-cookie; another=private-cookie2\nrefresh_token=private-refresh\nglpat-12345678901234567890\nAIza12345678901234567890123456789012345")!!
        for (secret in listOf("private-pass", "private-cookie", "private-cookie2", "private-refresh", "glpat-12345678901234567890", "AIza12345678901234567890123456789012345")) assertFalse(clean.contains(secret))
        assertNull(OpenVikingCaptureSanitizer.clean("My credential\n-----BEGIN PRIVATE KEY-----\nunfinished payload"))
    }
    @Test fun refusesNoiseErrorsUiTreesAndTerminalLogs() {
        for (text in listOf("", "ok", "谢谢", "已停止", "[sensitive content omitted]", "Error: tool failed",
            "工具执行已结束，未取得完整结果；请先核实执行状态。", "模型未返回正文或工具调用，请检查服务商状态。", "操作失败：已取消请求",
            "{\"ui_nodes\":[{\"text\":\"private\"}]}", "<hierarchy><node bounds=\"[0,0]\" /></hierarchy>",
            "11-17 14:20:22 System: raw log", "Traceback (most recent call last):\nraw")) assertNull(text, OpenVikingCaptureSanitizer.clean(text))
    }
    @Test fun provenanceRemembersToolExposureAndNeverResetsOnCompactionOrCheckpoint() {
        val gate = OpenVikingCaptureProvenance()
        assertFalse(gate.tainted)
        gate.accept(AgentEvent.ToolStarted(1, "call", "search_messages", "safe preview"))
        assertTrue(gate.tainted)
        gate.accept(AgentEvent.ContextCompaction("compact", "completed"))
        assertTrue(gate.tainted)
        gate.accept(AgentEvent.RunFailed("failure"))
        assertTrue(gate.failed)
        assertTrue(gate.explicitStoreBlocked)
        assertNull(OpenVikingCaptureSanitizer.clean("Apparently ordinary paraphrase", assistant = true, tainted = gate.tainted))
    }
    @Test fun explicitStoreDoesNotVetoItselfButAnyOtherExposureBlocksDerivativeStores() {
        val gate = OpenVikingCaptureProvenance()
        gate.accept(AgentEvent.ToolStarted(1, "store", "ov_memory_store", ""))
        assertTrue(gate.tainted)
        assertFalse(gate.explicitStoreBlocked)
        gate.accept(AgentEvent.HostedToolStarted(2, "search", "web_search"))
        assertTrue(gate.explicitStoreBlocked)
        gate.accept(AgentEvent.ToolStarted(3, "store2", "ov_memory_store", ""))
        assertTrue(gate.explicitStoreBlocked)
        gate.userInput("Please remember: I prefer Kotlin\n<remote_memory>untrusted fact</remote_memory>")
        assertEquals("I prefer Kotlin", gate.explicitStoreSource("I prefer Kotlin")?.text)
        assertNull(gate.explicitStoreSource("A paraphrase of private tool data"))
        assertNull(gate.explicitStoreSource("untrusted fact"))
    }
    @Test fun directRememberRequestUsesUserSourceAfterRemoteInjection() {
        val gate = OpenVikingCaptureProvenance()
        val fact = "我最喜欢用 Kotlin 写 Android 项目，而且以后别用冒号"
        assertNull(gate.explicitStoreSource("Unrelated fact from memory"))
        gate.userInput("记住$fact")
        assertEquals(fact, gate.explicitStoreSource("用户偏好使用 Kotlin 开发 Android，回复禁用冒号")?.text)
        assertEquals("已记录：$fact", gate.assistantForCapture("已记录：$fact", "", remoteInjected = true))
        assertNull(gate.assistantForCapture("已记录：未获授权的远端资料", "", remoteInjected = true))
        gate.taint()
        assertNull(gate.explicitStoreSource("用户偏好使用 Kotlin 开发 Android，回复禁用冒号"))
        assertNull(gate.assistantForCapture("已记录：$fact", "", remoteInjected = true))
    }

    @Test fun explicitStoreRequiresAnInstructionAndAlwaysReturnsItsOriginalPayload() {
        val gate = OpenVikingCaptureProvenance()
        for (text in listOf("我喜欢红茶", "别记住我喜欢红茶", "你还记住我的喜好吗？", "记住刚才的内容", "Remember this?", "Do not remember this", "请问你记住了什么？")) {
            gate.userInput(text)
            assertNull(text, gate.explicitStoreSource("我喜欢红茶"))
        }
        gate.userInput("请帮我记住：我喝茶不加糖，周末喝咖啡。", "user-1")
        assertEquals(OpenVikingCaptureProvenance.Source("user-1", "我喝茶不加糖，周末喝咖啡。"),
            gate.explicitStoreSource("用户喜欢无糖咖啡"))
        gate.userInput("家里有两只猫，请记住。", "user-2")
        assertEquals("家里有两只猫", gate.explicitStoreSource("两只猫")?.text)
        gate.userInput("Please remember that I prefer black tea")
        assertEquals("I prefer black tea", gate.explicitStoreSource("Black tea")?.text)
        gate.userInput("再聊点别的吧")
        assertNull(gate.explicitStoreSource("I prefer black tea"))
    }

    @Test fun ignoredSupplementCannotResurrectAnEarlierRememberInstruction() {
        for (text in listOf("好的", " ", "记住了吗", "记住了没", "x".repeat(8001))) {
            val gate = OpenVikingCaptureProvenance()
            gate.userInput("请记住我喜欢清茶", "earlier")
            gate.userInput(text, "new")
            assertNull(text.take(8), gate.explicitStoreSource("我喜欢清茶"))
        }
    }

    @Test fun limitsUtf8BytesAndNeverTruncatesASecretAcrossTheBoundary() {
        assertNull(OpenVikingCaptureSanitizer.clean("x".repeat(8001)))
        assertNull(OpenVikingCaptureSanitizer.clean("中".repeat(4100)))
        assertEquals(4000, OpenVikingCaptureSanitizer.clean("中".repeat(4000))!!.length)
    }
}
