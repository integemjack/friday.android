package com.integemjack.friday.proto

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.integemjack.friday.AppModel
import com.integemjack.friday.ui.normalizeTeamMode
import com.integemjack.friday.ui.teamModesOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedWriter
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 手机的 [FridayClient] 直接连 EDITH 真的网关（工作通道那一头跑的就是它），大脑也是真的，只有模型是假的。
 * 平时跳过；要跑先起好假模型（edith 仓库 tests/fake/model.py），再给这些环境变量：
 *   EDITH_FRIDAY=网关程序  EDITH_HOME=空的数据目录（config.json 指向假模型）  EDITH_BIN=大脑程序
 *   EDITH_FRIDAY_DIRECTORY=工作目录（放一个 old.txt）  EDITH_FRIDAY_CHANNEL=work
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveEdithTest {
    private val program = System.getenv("EDITH_FRIDAY").orEmpty()
    private var process: Process? = null
    private lateinit var client: FridayClient
    private lateinit var rpc: RpcClient

    /** 每种事件一共收了多少字 */
    private val got = ConcurrentHashMap<String, AtomicLong>()
    private val state get() = client.state.value
    private val chat get() = state.chat
    private val work = File(System.getenv("EDITH_FRIDAY_DIRECTORY") ?: "/")

    @Before
    fun start() {
        assumeTrue("没给 EDITH_FRIDAY，跳过", program.isNotEmpty())
        val running = ProcessBuilder(program, "--attach").redirectError(File(System.getenv("EDITH_HOME"), "gateway.log")).start()
        process = running
        val out: BufferedWriter = running.outputStream.bufferedWriter()
        rpc = RpcClient(
            sendFn = { line -> synchronized(out) { out.write(line); out.newLine(); out.flush() } },
            closeFn = { runCatching { out.close() } },
        )
        Thread {
            running.inputStream.bufferedReader().forEachLine { line ->
                val method = Regex("\"method\":\"([^\"]+)\"")
                if ("\"result\":" !in line) {
                    (method.find(line.takeLast(400)) ?: method.find(line.take(400)))?.let {
                        got.getOrPut(it.groupValues[1]) { AtomicLong() }.addAndGet(line.length.toLong())
                    }
                }
                rpc.handleMessage(line)
            }
        }.start()
        client = AppModel(ApplicationProvider.getApplicationContext<Application>()).client
        runBlocking { client.greetForTest(rpc) }
    }

    @After
    fun stop() {
        process?.outputStream?.close()
        process?.waitFor()
    }

    private fun until(what: String, seconds: Int = 40, check: () -> Boolean) {
        val end = System.currentTimeMillis() + seconds * 1000
        while (System.currentTimeMillis() < end) {
            if (check()) return
            Thread.sleep(30)
        }
        throw AssertionError("等不到：$what\n消息：${chat?.messages?.map { it.role + "：" + it.text.take(80) + " " + it.error }}\n${chat?.runtime}\n${state.activities}")
    }

    private fun idle() = chat?.runtime?.let { !it.generating && it.queue.isEmpty() } == true

    /** 说一句、等它做完 */
    private fun turn(text: String, files: List<String> = emptyList()) {
        val before = chat!!.messages.size
        runBlocking { client.submit(text, files) }
        until("「${text.take(20)}」做完") { chat!!.messages.size >= before + 2 && idle() }
    }

    /** 假模型照着念，连 EDITH 附的发出时间也念了 */
    private val ChatMessage.said get() = text.substringBefore("\n\n（发出时间")

    private fun tools() = chat!!.messages.last().blocks.mapNotNull(::blockTool)

    /** 手里拼出来的和服务端整段的一样 */
    private fun sameAsServer() = runBlocking {
        val whole = (rpc.request("message.get", kotlinx.serialization.json.buildJsonObject {
            put("conversationID", JsonPrimitive(chat!!.id))
            put("messageID", JsonPrimitive(chat!!.messages.last().id))
        }) as kotlinx.serialization.json.JsonObject)
        assertEquals(ChatMessage.fromJson(whole["message"] as kotlinx.serialization.json.JsonObject).blocks, chat!!.messages.last().blocks)
        assertEquals(whole.long("version"), chat!!.versions[chat!!.messages.last().id])
    }

    @Test
    fun `连上、设置、文件`(): Unit = runBlocking {
        val server = state.lastServer!!
        assertTrue(server.displayName, Regex("EDITH \\d+\\.\\d+\\.\\d+").matches(server.displayName))
        assertEquals(listOf("delegatesHeavy", "ultra"), teamModesOf(state.teamModes).map { it.raw })
        assertTrue(state.hasFeature("conversationPaging"))
        assertTrue(state.usableEngines.isNotEmpty())
        val id = client.newConversation()
        client.setThinking(id, "high")
        client.setTeamMode(id, "ultra")
        client.setEngine(id, state.engines.first().id)
        client.setWorkingDirectory(id, work.path)
        until("设置改过来") { state.summaries.firstOrNull { it.id == id }?.let { it.thinking == "high" && it.teamMode == "ultra" } == true }
        client.setTeamMode(id, "delegatesHeavy")
        until("任务模式") { normalizeTeamMode(state.summaries.first { it.id == id }.teamMode, state.teamModes) == "delegatesHeavy" }
        assertTrue(client.listDirectory(work.path).entries.any { it.name == "old.txt" || it.name == "work" } || work.list()!!.isNotEmpty())
        client.renameConversation(id, "新名字")
        client.setPinned(id, true)
        until("改名、置顶") { state.summaries.first().let { it.id == id && it.title == "新名字" && it.pinned } }
        client.refreshUsage(true)
        client.refreshLoops()
        client.removeConversation(id)
        until("删掉") { state.summaries.none { it.id == id } }
    }

    @Test
    fun `附件传上去、画得出来、取得回来`(): Unit = runBlocking {
        client.newConversation()
        val picture = File(work, "照片一.png").apply { writeBytes(ByteArray(1_500_000) { (it * 7).toByte() }) }
        var progress = 0f
        val path = client.uploadFile(picture) { progress = it }
        assertEquals(1f, progress)
        turn("原样回答：看到了", listOf(path))
        val (words, files) = splitAttached(chat!!.messages.first { it.role == "user" }.text)
        assertEquals("原样回答：看到了" to listOf(path), words to files)
        val cache = File.createTempFile("cache", "").apply { delete(); mkdirs() }
        val loaded = MediaLoader(client, cache).load(MediaSource.ToolPath(mediaKindOf(path), path, null))
        assertTrue("$loaded", loaded is MediaResult.Ready && loaded.file.readBytes().contentEquals(picture.readBytes()))
        // 读图片的那一步：图直接显示
        turn("调用工具 read_file 参数 {\"path\":\"照片一.png\"}")
        assertEquals(listOf("照片一.png"), toolFiles(tools().first { it.name == "read_file" }))
    }

    @Test
    fun `边写边收、停、排队、补充`(): Unit = runBlocking {
        client.newConversation()
        got.clear()
        client.submit("慢很久，写一段")
        until("出字") { chat!!.messages.lastOrNull()?.let { it.role == "assistant" && it.text.length > 5 } == true }
        sameTree()
        client.submit("补一句")
        until("它看到之前列在排着的里") { chat!!.runtime!!.queue.map { it.text } == listOf("补一句") }
        client.removeQueued(chat!!.runtime!!.queue.first().id)
        until("撤掉") { chat!!.runtime!!.queue.isEmpty() }
        client.stop()
        until("停下") { chat!!.runtime?.generating == false }
        until("标上已停止") { chat!!.messages.last { it.role == "assistant" }.stoppedByUser }
        sameAsServer()
        turn("原样回答：接着说")
        assertEquals("接着说", chat!!.messages.last().said)
        sameAsServer()
    }

    private fun sameTree() = assertEquals(chat!!.order.size, chat!!.order.toSet().size)

    @Test
    fun `出错重试、改一句重发、切回原来那支`(): Unit = runBlocking {
        client.newConversation()
        turn("原样回答：第一句")
        client.submit("出错测试")
        until("出错") { chat!!.runtime?.canRetry == true && chat!!.messages.last().error != null }
        client.retry()
        until("重试好了") { idle() && chat!!.messages.size == 4 && chat!!.messages.last().let { it.error == null && "做完了" in it.text } }
        val second = chat!!.messages[2].id
        rpc.request("runner.submit", kotlinx.serialization.json.buildJsonObject {
            put("conversationID", JsonPrimitive(chat!!.id))
            put("text", JsonPrimitive("原样回答：换一支"))
            put("replacing", JsonPrimitive(second))
        })
        until("换了一支") { idle() && chat!!.messages.last().said == "换一支" }
        val branch = chat!!.branches.values.first { it.count == 2 }
        assertEquals(1, branch.index)
        client.selectBranch(branch.siblings[0], branch.parentKey)
        // 手机先在本地换过去，那台换完后这一支的编号变成主干的
        until("切回去") { chat!!.messages.getOrNull(2)?.let { it.id == second && it.text == "出错测试" } == true && chat!!.messages.size == 4 }
        sameAsServer()
    }

    @Test
    fun `批准、回答提问`(): Unit = runBlocking {
        client.newConversation()
        File(work, "old.txt").writeText("x")
        client.submit("调用工具 run_shell 参数 {\"command\":\"rm old.txt\"}")
        fun waiting() = state.activities.flatMap { it.approvals }
        until("待确认") { waiting().isNotEmpty() }
        assertTrue(client.resolveApproval(waiting().first().eventID, true).isSuccess)
        until("做完") { idle() && tools().firstOrNull()?.status == "succeeded" }
        assertFalse(File(work, "old.txt").exists())
        client.submit("调用工具 run_shell 参数 {\"command\":\"rm -rf 别的\"}")
        until("待确认") { waiting().isNotEmpty() }
        client.resolveApproval(waiting().first().eventID, false)
        until("拒绝了") { idle() && tools().firstOrNull()?.status == "denied" }
        client.submit(
            "调用工具 ask_user 参数 {\"questions\":[{\"question\":\"要哪个\",\"options\":[{\"label\":\"甲\"},{\"label\":\"乙\"}]}]}"
        )
        until("在问") { waiting().any { it.isQuestion } }
        val question = waiting().first { it.isQuestion }
        assertEquals(listOf("甲", "乙"), question.questions!!.first().options.map { it.label })
        client.resolveApproval(question.eventID, true, answers = listOf("乙"))
        until("答完") { idle() && waiting().isEmpty() && tools().first().status == "succeeded" }
        assertTrue(tools().first().result, "乙" in tools().first().result)
    }

    @Test
    fun `子智能体、终端`(): Unit = runBlocking {
        client.newConversation()
        client.submit("派活测试，慢一点")
        until("派出去") { state.team.any { it.running } }
        until("卡片里有它的记录") { chat!!.messages.any { m -> m.blocks.mapNotNull(::blockTool).any { it.transcript.isNotEmpty() } } }
        until("都做完", 90) { idle() && state.team.none { it.running } }
        assertTrue(chat!!.messages.flatMap { it.blocks }.mapNotNull(::blockTool).any { it.agentName != null && it.status == "succeeded" })
        sameAsServer()
        client.submit("派活测试，慢一点，再慢点")
        until("又派出去") { state.team.any { it.running } }
        client.stopAgent(state.team.first { it.running }.id)
        until("停掉它") { state.team.none { it.running } }
        client.stopAll()
        until("全停") { chat!!.runtime?.generating == false }
        turn("调用工具 run_in_terminal 参数 {\"command\":\"echo 终端好了; sleep 60\"}")
        until("终端") { state.terminals.isNotEmpty() }
        val terminal = state.terminals.first().id
        var shown = ""
        until("终端里的字") { shown = runBlocking { client.terminalOutput(terminal) }; "终端好了" in shown }
        client.closeTerminal(terminal)
        until("关掉终端") { state.terminals.none { it.id == terminal } }
    }

    @Test
    fun `长会话分批、断了重连`(): Unit = runBlocking {
        client.newConversation()
        val id = chat!!.id
        repeat(35) { turn("原样回答：第 $it 句") }
        client.closeConversation()
        client.subscribeConversation(id)
        assertTrue("一共 70 条，只该先给一部分：${chat!!.messages.size}", chat!!.hasOlder && chat!!.messages.size < 70)
        turn("原样回答：新的一句")
        while (chat!!.hasOlder) client.loadOlderMessages()
        assertEquals(72, chat!!.messages.size)
        assertEquals("原样回答：第 0 句", chat!!.messages.first().text)
        assertEquals("新的一句", chat!!.messages.last().said)
    }

    @Test
    fun `写得长的只收多出来的`(): Unit = runBlocking {
        client.newConversation()
        turn("原样回答：" + "很长的一段话，".repeat(2000))
        got.clear()
        turn("原样回答：短")
        val chats = listOf("conversation", "message", "message.patch", "summaries").sumOf { got[it]?.get() ?: 0L }
        assertTrue("又发了一遍长的（一条一万四千字）：$got", chats < 12_000)
        assertNull(chat!!.messages.last().error)
    }

    @Test
    fun `助手`(): Unit = runBlocking {
        client.subscribeAssistant()
        assertNull(state.assistantError)
        assertNotNull(state.assistant)
        client.updateAssistantConfig("ambientCalls", JsonPrimitive(true))
        until("改了设置") { state.assistant?.config?.ambientCalls == true }
        client.setAssistantEnabled(true)
        until("开了") { state.assistant?.config?.enabled == true }
        val note = client.uploadFile(File(work, "便条.txt").apply { writeText("买菜") })
        client.sayToAssistant("只聊天：你好", listOf(note))
        until("助手回") { state.assistantEntries.any { it.kind == "assistant" && !it.streaming && it.text.isNotBlank() } }
        assertEquals(listOf(note), state.assistantEntries.first { it.kind == "user" }.attachments)
        client.loadOlderAssistant()
        assertFalse(state.assistantHasOlder)
        client.setAssistantEnabled(false)
    }
}
