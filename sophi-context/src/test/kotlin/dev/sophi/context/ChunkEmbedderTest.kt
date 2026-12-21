package dev.sophi.context

import dev.sophi.store.arcade.ArcadeStore
import dev.sophi.store.arcade.EmbeddedArcadeStore
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.ServerSocket

class ChunkEmbedderTest : FunSpec({
    fun indexed(files: Map<String, String>): ArcadeStore =
        indexedStore(autoClose(EmbeddedArcadeStore.open(tempdir().toPath())), tempdir().toPath(), files)
    fun count(s: ArcadeStore, sql: String) = (s.query(sql).single()["n"] as Number).toInt()

    test("embeds docs first, shares one vector per identical chunk, then reports nothing pending") {
        val s = indexed(mapOf("README.md" to "# Cars\n\nAbout the car.\n", "a/A.kt" to "class Same", "b/B.kt" to "class Same"))
        val fake = FakeEmbeddings()
        val e = ChunkEmbedder(fake, "fake", batch = 1).also { it.prepare(s) }
        e.embedPending(s, max = 1) shouldBe 1
        fake.seen.single() shouldContain "README.md"          // docs first
        while (e.embedPending(s) > 0) Unit
        count(s, "SELECT count(*) AS n FROM ChunkVec") shouldBe 2   // README + one shared "class Same"
        count(s, "SELECT count(*) AS n FROM Chunk WHERE vec IS NULL") shouldBe 0
        fake.seen.size shouldBe 2
    }

    test("a cancelled embedPending stops between batches") {
        val s = indexed(mapOf("a/A.kt" to "class A", "b/B.kt" to "class B"))
        val fake = FakeEmbeddings()
        val e = ChunkEmbedder(fake, "fake", batch = 1).also { it.prepare(s) }
        var calls = 0
        e.embedPending(s, cancelled = { calls++ > 0 })
        fake.seen.size shouldBe 1
        count(s, "SELECT count(*) AS n FROM Chunk WHERE vec IS NULL") shouldBe 1
    }

    test("ChunkVec survives a rebuild: re-embedding after a rescan marks chunks done without calling the provider") {
        val s = autoClose(EmbeddedArcadeStore.open(tempdir().toPath()))
        val fake = FakeEmbeddings()
        val e = ChunkEmbedder(fake, "fake")
        indexedStore(s, tempdir().toPath(), mapOf("a/A.kt" to "class Car"), e)
        val calls = fake.seen.size
        calls shouldBe 1
        val ix = Indexer(s, GitProbe.none)
        ix.rebuildIfStale(schemaVersion = 99)
        ix.scan("p")
        count(s, "SELECT count(*) AS n FROM Chunk WHERE vec IS NULL") shouldBe 1
        while (e.embedPending(s) > 0) Unit
        fake.seen.size shouldBe calls
        count(s, "SELECT count(*) AS n FROM Chunk WHERE vec IS NULL") shouldBe 0
    }

    test("a model or dims change drops every vector and re-embeds") {
        val s = indexed(mapOf("a/A.kt" to "class Car"))
        ChunkEmbedder(FakeEmbeddings(4), "m1").also { it.prepare(s); while (it.embedPending(s) > 0) Unit }
        val e2 = ChunkEmbedder(FakeEmbeddings(6), "m2").also { it.prepare(s) }
        count(s, "SELECT count(*) AS n FROM ChunkVec") shouldBe 0
        while (e2.embedPending(s) > 0) Unit
        s.nearestVectors(ContextSchema.CHUNKVEC, "emb", FloatArray(6).also { it[0] = 1f }, 5).size shouldBe 1
        s.query("SELECT model, dims FROM ContextMeta WHERE id = 'embed'").single().let { it["model"] shouldBe "m2"; (it["dims"] as Number).toInt() shouldBe 6 }
    }

    test("non-loopback URLs are refused with one log line; loopback is accepted; unset or blank knob = off") {
        val logs = mutableListOf<String>()
        ChunkEmbedder.create("https://api.openai.com/v1", "m", 8) { logs += it }.shouldBeNull()
        ChunkEmbedder.create("http://10.0.0.5:1234/v1", "m", 8) { logs += it }.shouldBeNull()
        ChunkEmbedder.create("http://localhost.evil.com/v1", "m", 8) { logs += it }.shouldBeNull()
        logs.size shouldBe 3
        listOf("http://localhost:1234/v1", "http://127.0.0.1:1234/v1", "http://[::1]:1234/v1").forEach {
            ChunkEmbedder.create(it, "m", 8) { l -> logs += l }.shouldNotBeNull()
        }
        logs.size shouldBe 3
        ChunkEmbedder.fromKnobs(emptyMap()).shouldBeNull()
        ChunkEmbedder.fromKnobs(mapOf("SOPHI_CONTEXT_EMBED" to "")).shouldBeNull()
        ChunkEmbedder.fromKnobs(mapOf("SOPHI_CONTEXT_EMBED" to "  ")).shouldBeNull()
        ChunkEmbedder.fromKnobs(mapOf("SOPHI_CONTEXT_EMBED" to "nomic", "SOPHI_CONTEXT_EMBED_DIMS" to "512"))!!.provider.dimensions shouldBe 512
    }

    test("queryVector is null when the provider fails") {
        ChunkEmbedder(FakeEmbeddings(fail = true), "m").queryVector("car").shouldBeNull()
    }

    test("queryVector gives up after the query timeout when the embedding server hangs") {
        ServerSocket(0).use { server ->   // accepts the connection, never answers
            val hung = Thread { runCatching { while (true) server.accept() } }.apply { isDaemon = true; start() }
            val e = ChunkEmbedder.create("http://127.0.0.1:${server.localPort}/v1", "m", 8, queryTimeoutMillis = 300).shouldNotBeNull()
            val t0 = System.currentTimeMillis()
            e.queryVector("car").shouldBeNull()
            (System.currentTimeMillis() - t0) shouldBeLessThan 3_000L
            hung.interrupt()
        }
    }

    /** A local OpenAI-compatible server listing [models]; /embeddings answers a 3-dim vector, or 500 when [embedOk] is false. */
    fun server(models: List<String>, embedOk: Boolean = true, hits: MutableList<String> = mutableListOf()): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/v1/") { ex ->
                hits += ex.requestURI.path
                val (code, body) = when (ex.requestURI.path) {
                    "/v1/models" -> 200 to models.joinToString(",", """{"data":[""", "]}") { """{"id":"$it"}""" }
                    "/v1/embeddings" -> if (embedOk) 200 to """{"data":[{"index":0,"embedding":[0.1,0.2,0.3]}]}""" else 500 to "no"
                    else -> 404 to ""
                }
                val bytes = body.toByteArray(); ex.sendResponseHeaders(code, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            start()
        }.also { s -> afterSpec { s.stop(0) } }
    fun HttpServer.url() = "http://127.0.0.1:${address.port}/v1"

    test("detect finds an embedding model on a local server and reads its dimensions from one call") {
        val s = server(listOf("qwen3-8b", "text-embedding-nomic-embed-text-v1.5"))
        val e = ChunkEmbedder.detect(emptyMap(), listOf("http://127.0.0.1:1/v1", s.url())).shouldNotBeNull()
        e.model shouldBe "text-embedding-nomic-embed-text-v1.5"
        e.provider.dimensions shouldBe 3
    }

    test("detect is off when no server lists a working embedding model") {
        ChunkEmbedder.detect(emptyMap(), listOf(server(listOf("qwen3-8b")).url())).shouldBeNull()
        ChunkEmbedder.detect(emptyMap(), listOf(server(listOf("nomic-embed-text"), embedOk = false).url())).shouldBeNull()
        ChunkEmbedder.detect(emptyMap(), emptyList()).shouldBeNull()
    }

    test("detect never asks a server that is not on this computer") {
        val t0 = System.currentTimeMillis()
        ChunkEmbedder.detect(emptyMap(), listOf("http://192.0.2.1:1234/v1", "https://api.openai.com/v1"), timeout = java.time.Duration.ofSeconds(5)).shouldBeNull()
        (System.currentTimeMillis() - t0) shouldBeLessThan 1_000L
    }

    test("SOPHI_CONTEXT_EMBED wins over detection and probes nothing") {
        val hits = mutableListOf<String>()
        val s = server(listOf("bge-m3"), hits = hits)
        ChunkEmbedder.detect(mapOf("SOPHI_CONTEXT_EMBED" to "mine"), listOf(s.url()))!!.model shouldBe "mine"
        hits shouldBe emptyList()
    }
    test("detect picks the model the index was embedded with first, on whichever local server has it") {
        val a = server(listOf("bge-m3")); val b = server(listOf("nomic-embed-text"))
        ChunkEmbedder.detect(emptyMap(), listOf(a.url(), b.url()), prefer = "nomic-embed-text")!!.model shouldBe "nomic-embed-text"
        ChunkEmbedder.detect(emptyMap(), listOf(a.url(), b.url()), prefer = "gone-model")!!.model shouldBe "bge-m3"
    }
})
