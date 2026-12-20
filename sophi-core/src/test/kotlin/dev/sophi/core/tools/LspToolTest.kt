package dev.sophi.core.tools

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.writeText

/**
 * An in-process language server: answers requests with [answer], publishes one diagnostic per didOpen/didChange,
 * first empty, and asks the client for its configuration once, recording what came back in [seen].
 */
private class FakeServer(val answer: (String, JsonElement?) -> JsonElement = { _, _ -> JsonNull }) {
    val seen = CopyOnWriteArrayList<String>()
    private val toClient = PipedOutputStream()
    private val fromClient = PipedInputStream(1 shl 16)
    val clientIn = PipedInputStream(toClient, 1 shl 16)
    val clientOut = PipedOutputStream(fromClient)
    private fun send(o: JsonObject) = synchronized(toClient) { writeLspMessage(toClient, o.toString()) }

    init {
        Thread {
            while (true) {
                val msg = Json.parseToJsonElement(readLspMessage(fromClient) ?: break).jsonObject
                val method = msg["method"]?.jsonPrimitive?.content
                val id = msg["id"]
                seen += method ?: "response ${msg["result"]}"
                when {
                    method == null -> {}
                    method == "initialize" -> {
                        send(buildJsonObject { put("jsonrpc", "2.0"); put("id", 900); put("method", "workspace/configuration")
                            put("params", buildJsonObject { put("items", JsonArray(listOf(JsonObject(emptyMap()), JsonObject(emptyMap())))) }) })
                        send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id!!); put("result", buildJsonObject { put("capabilities", JsonObject(emptyMap())) }) })
                    }
                    method == "textDocument/didOpen" || method == "textDocument/didChange" -> {
                        val uri = msg["params"]!!.jsonObject["textDocument"]!!.jsonObject["uri"]!!
                        // like typescript-language-server: an empty set first, the real one a moment later
                        send(buildJsonObject { put("jsonrpc", "2.0"); put("method", "textDocument/publishDiagnostics")
                            put("params", Json.parseToJsonElement("""{"uri":$uri,"diagnostics":[]}""")) })
                        Thread.sleep(150)
                        send(buildJsonObject { put("jsonrpc", "2.0"); put("method", "textDocument/publishDiagnostics")
                            put("params", Json.parseToJsonElement("""{"uri":$uri,"diagnostics":[{"range":{"start":{"line":1,"character":4},"end":{"line":1,"character":5}},"severity":1,"source":"fake","message":"Unresolved reference: y"}]}""")) })
                    }
                    id != null -> send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("result", answer(method, msg["params"])) })
                }
            }
        }.apply { isDaemon = true }.start()
    }
}

class LspToolTest : FunSpec({
    fun Path.uri() = toUri().toString()

    test("the client initializes, answers the server's own requests and returns results") {
        val server = FakeServer { m, _ -> if (m == "ping") JsonPrimitive("pong") else JsonNull }
        val client = LspClient(server.clientIn, server.clientOut)
        client.initialize(Path.of("/w"))
        client.request("ping", JsonObject(emptyMap())) shouldBe JsonPrimitive("pong")
        server.seen.take(2) shouldBe listOf("initialize", "response [null,null]")
        server.seen.contains("initialized") shouldBe true
        client.close()
    }

    fun fixture(answer: (String, JsonElement?) -> JsonElement): Pair<LspTool, Path> {
        val root = tempdir().toPath()
        root.resolve("a.kt").writeText("val x = 1\nval z = y\n")
        val tool = LspTool(root, null, find = { Path.of("/bin/$it") }) { _, _ -> FakeServer(answer).let { LspClient(it.clientIn, it.clientOut) } }
        return tool to root
    }

    test("diagnostics list the file's problems with 1-based positions") {
        val (tool, _) = fixture { _, _ -> JsonNull }
        runBlocking { tool.execute("""{"action":"diagnostics","path":"a.kt"}""") } shouldBe "a.kt:2:5 error: Unresolved reference: y (fake)"
        tool.close()
    }

    test("definition sends a 0-based position and shows where it lands with the line") {
        var asked: JsonElement? = null
        lateinit var root: Path
        val (tool, r) = fixture { m, p ->
            asked = p
            if (m == "textDocument/definition") Json.parseToJsonElement("""[{"uri":"${root.resolve("a.kt").uri()}","range":{"start":{"line":0,"character":4},"end":{"line":0,"character":5}}}]""")
            else JsonNull
        }
        root = r
        runBlocking { tool.execute("""{"action":"definition","path":"a.kt","line":2,"column":9}""") } shouldBe "a.kt:1:5  val x = 1"
        asked!!.jsonObject["position"]!!.jsonObject.let { it["line"]!!.jsonPrimitive.int to it["character"]!!.jsonPrimitive.int } shouldBe (1 to 8)
        tool.close()
    }

    test("references ask to include the declaration; nothing found says so") {
        var asked: JsonElement? = null
        val (tool, _) = fixture { _, p -> asked = p; JsonArray(emptyList()) }
        runBlocking { tool.execute("""{"action":"references","path":"a.kt","line":1,"column":5}""") } shouldBe "No references found."
        asked!!.jsonObject["context"]!!.jsonObject["includeDeclaration"] shouldBe JsonPrimitive(true)
        tool.close()
    }

    test("hover flattens markup") {
        val (tool, _) = fixture { m, _ ->
            if (m == "textDocument/hover") Json.parseToJsonElement("""{"contents":{"kind":"markdown","value":"```kotlin\nval x: Int\n```"}}""") else JsonNull
        }
        runBlocking { tool.execute("""{"action":"hover","path":"a.kt","line":1,"column":5}""") } shouldBe "```kotlin\nval x: Int\n```"
        tool.close()
    }

    test("a server that fails to initialize is stopped, not left running") {
        val root = tempdir().toPath()
        root.resolve("a.kt").writeText("val x = 1\n")
        var closed = 0
        val tool = LspTool(root, null, find = { Path.of("/bin/$it") }) { _, _ ->
            val toClient = PipedOutputStream()
            val fromClient = PipedInputStream(1 shl 16)
            val clientIn = PipedInputStream(toClient, 1 shl 16)
            val clientOut = PipedOutputStream(fromClient)
            Thread {
                val id = Json.parseToJsonElement(readLspMessage(fromClient)!!).jsonObject["id"]!!
                writeLspMessage(toClient, buildJsonObject { put("jsonrpc", "2.0"); put("id", id)
                    put("error", buildJsonObject { put("code", -32603); put("message", "boom") }) }.toString())
            }.apply { isDaemon = true }.start()
            LspClient(clientIn, clientOut) { closed++ }
        }
        runBlocking { tool.execute("""{"action":"diagnostics","path":"a.kt"}""") } shouldBe "Error: kotlin-language-server failed: boom"
        closed shouldBe 1
        tool.close()
        closed shouldBe 1
    }

    test("no server installed: says which one to install") {
        val root = tempdir().toPath()
        root.resolve("a.py").writeText("x = 1\n")
        val tool = LspTool(root, null, find = { null })
        runBlocking { tool.execute("""{"action":"hover","path":"a.py","line":1,"column":1}""") } shouldBe
            "Error: no language server for .py files is installed on this computer. Install pyright (it brings pyright-langserver) and make sure it is on PATH."
        root.resolve("a.xyz").writeText("")
        runBlocking { tool.execute("""{"action":"diagnostics","path":"a.xyz"}""") } shouldStartWith "Error: SoPhi knows no language server for .xyz files"
    }

    test("a path outside the workspace is refused; a missing line is asked for") {
        val (tool, _) = fixture { _, _ -> JsonNull }
        runBlocking { tool.execute("""{"action":"hover","path":"../etc/passwd.kt","line":1,"column":1}""") } shouldStartWith "Error: "
        runBlocking { tool.execute("""{"action":"hover","path":"a.kt"}""") } shouldContain "line and column"
        tool.riskLevel("""{"action":"hover","path":"a.kt"}""") shouldBe RiskLevel.CAUTION
        tool.effects("""{"action":"hover","path":"a.kt"}""") shouldBe setOf(EffectKind.PROCESS)
        tool.close()
    }
})
