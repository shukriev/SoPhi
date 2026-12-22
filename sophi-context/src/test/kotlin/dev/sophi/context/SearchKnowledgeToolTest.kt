package dev.sophi.context

import dev.sophi.context.tools.searchKnowledgeTool
import dev.sophi.core.session.SessionIdContext
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.nio.file.Files

class SearchKnowledgeToolTest : FunSpec({
    fun kb() = autoClose(KnowledgeBase(tempdir().toPath(), embedder = { null }, drainEveryMillis = 50, staleMillis = 0).start())
        .also { it.awaitReady(10_000) shouldBe true }

    test("returns numbered passages with citations from the session's stores only") {
        val k = kb(); val d = tempdir().toPath()
        Files.writeString(d.resolve("a.md"), "# Tusks\n\nThe walrus has long tusks.\n")
        val other = tempdir().toPath().also { Files.writeString(it.resolve("b.md"), "walrus elsewhere\n") }
        k.add("research", d); k.add("other", other)
        val tool = searchKnowledgeTool(k, waitMillis = 10_000) { sid -> if (sid == "s1") listOf("research") else emptyList() }
        val out = runBlocking { withContext(SessionIdContext("s1")) { tool.execute("""{"query":"walrus"}""") } }
        out shouldBe "[1] ${d.toRealPath().resolve("a.md")}, lines 1-3\n    # Tusks The walrus has long tusks."
        runBlocking { withContext(SessionIdContext("s1")) { tool.execute("""{"query":"zeppelin"}""") } } shouldBe
            "No passages in research match \"zeppelin\"."
        runBlocking { withContext(SessionIdContext("s2")) { tool.execute("""{"query":"walrus"}""") } } shouldBe
            "No knowledge store is attached to this session — start it with --kb <store>."
    }

    test("a knowledge base that is not ready says so") {
        val k = autoClose(KnowledgeBase(tempdir().toPath(), embedder = { null }))
        runBlocking { searchKnowledgeTool(k) { listOf("x") }.execute("""{"query":"a"}""") } shouldBe "knowledge index not ready — try again in a moment"
    }
})
