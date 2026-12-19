package dev.sophi.memory.jane

import dev.sophi.ai.api.EmbeddingProvider
import dev.sophi.memory.FakeEmbeddingProvider
import dev.sophi.memory.RecallQuery
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import kotlinx.coroutines.runBlocking

class EmbedderCalibrationTest : FunSpec({
    test("multilingual-e5-large-instruct, under any server's name for it, gets its calibrated thresholds") {
        listOf("multilingual-e5-large-instruct", "text-embedding-multilingual-e5-large-instruct").forEach { model ->
            val c = JanesPalaceConfig().forEmbedder(model)
            c.relevanceFloor shouldBe 0.641
            c.sensitiveFloor shouldBe 0.698
            c.restrictedFloor shouldBe 0.795
            c.relevanceMargin shouldBe 0.024
            c.sensitiveMargin shouldBe 0.057
            c.mergeThreshold shouldBe 0.953
            c.repetitionThreshold shouldBe 0.887
            c.queryPrefix shouldStartWith "Instruct: "
        }
    }

    test("nomic and unknown models keep today's thresholds and no query instruction") {
        listOf("nomic-embed-text", "text-embedding-3-small", "fake").forEach { model ->
            JanesPalaceConfig().forEmbedder(model) shouldBe JanesPalaceConfig()
        }
    }

    test("an e5 palace prefixes recall and search queries, never the memories it stores") {
        val sent = mutableListOf<String>()
        val spy = object : EmbeddingProvider {
            val fake = FakeEmbeddingProvider()
            override val dimensions = fake.dimensions
            override suspend fun embed(texts: List<String>): List<FloatArray> { sent += texts; return fake.embed(texts) }
        }
        val palace = JanesPalace(JanesPalaceConfig(home = tempdir().toPath(), sessionModel = "m"), null, spy,
            "multilingual-e5-large-instruct")
        runBlocking {
            palace.rememberCommitment("Book the offsite venue", "s", 500L)
            val stored = sent.toList()
            stored.isEmpty() shouldBe false
            stored.forEach { it.startsWith("Instruct:") shouldBe false }
            sent.clear()
            palace.recall(RecallQuery("s", "where is the offsite", 1_000L))
            palace.search("parking permit", 3)
        }
        palace.close()
        sent.size shouldBe 2
        sent.forEach { it shouldStartWith "Instruct: " }
        sent[0].endsWith("\nQuery: where is the offsite") shouldBe true
    }
})
