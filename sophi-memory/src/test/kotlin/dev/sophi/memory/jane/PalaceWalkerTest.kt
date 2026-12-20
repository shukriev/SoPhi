package dev.sophi.memory.jane

import dev.sophi.memory.FakeEmbeddingProvider
import dev.sophi.memory.RecallQuery
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.float

private const val DAY = 24 * 3_600_000L

class PalaceWalkerTest : FunSpec({
    val fake = FakeEmbeddingProvider()

    class Rig {
        val store = PalaceStore(tempdir().toPath())
        val profile = UserProfile(store)
        val config = JanesPalaceConfig()
        val walker = PalaceWalker(store, profile, fake, config)
        suspend fun add(id: String, text: String, room: Room = Room.EPISODES,
                        salience: Double = 0.8, at: Long = 0L,
                        sensitivity: Sensitivity = Sensitivity.PERSONAL,
                        provenance: Provenance = Provenance.USER_DIRECT): Memory {
            val m = Memory(id, text, room, salience, SalienceSignals(0.0, 0.0, 0.0, 0.0, 1.0),
                sensitivity, provenance, at, at, "s")
            store.upsertMemory(m)
            val v = fake.embed(listOf(text)).single()
            store.putEmbedding(id, "fake", v)
            return m
        }
        suspend fun walk(input: String, nowMs: Long = DAY) =
            walker.walk(RecallQuery("s1", input, nowMs), fake.embed(listOf(input)).single())
    }

    // Real nomic geometry (invented text, embeddings saved from LM Studio): unrelated pairs score a median
    // ~0.42, so the fixed 0.25/0.35 floors filtered nothing and every query recalled almost the whole store.
    test("on nomic embeddings, recall keeps answers and drops unrelated memories") {
        val fx = Json.parseToJsonElement(javaClass.getResource("/nomic-recall-fixture.json")!!.readText()).jsonObject
        fun vecs(key: String) = fx.getValue(key).jsonArray.map { v -> v.jsonArray.map { it.jsonPrimitive.float }.toFloatArray() }
        val queries = fx.getValue("queries").jsonArray.map { it.jsonPrimitive.content }
        val texts = fx.getValue("memories").jsonArray.map { it.jsonPrimitive.content }
        val (q, m) = vecs("q") to vecs("m")
        val store = PalaceStore(tempdir().toPath())
        texts.forEachIndexed { i, text ->
            // Index 7 is a health fact: SENSITIVE.
            val sens = if (i == 7) Sensitivity.SENSITIVE else Sensitivity.PERSONAL
            store.upsertMemory(Memory("m$i", text, Room.KNOWLEDGE, 0.8, SalienceSignals(0.0, 0.0, 0.0, 0.0, 1.0),
                sens, Provenance.USER_DIRECT, 0L, 0L, "s"))
            store.putEmbedding("m$i", "nomic", m[i])
        }
        val walker = PalaceWalker(store, UserProfile(store), fake, JanesPalaceConfig(neighborsPerHit = 0))
        val recalled = queries.indices.map { i ->
            walker.walk(RecallQuery("s1", queries[i], DAY), q[i])?.memoryIds.orEmpty().toSet()
        }
        // A guard, not a calibration: these pass by small margins (q10's answer clears its floor by ~0.001, 18
        // unrelated vs 20, m7 by 0.015), so retuning the margins may flip them. Neighbor expansion is off: this
        // counts direct hits only; each one still pulls in its nearest same-room memories in production.
        queries.indices.count { i -> "m$i" in recalled[i] } shouldBeGreaterThanOrEqual 10
        queries.indices.sumOf { i -> recalled[i].count { it != "m$i" } } shouldBeLessThanOrEqual 20
        queries.indices.filter { i -> "m7" in recalled[i] } shouldBe listOf(7)
    }

    test("on e5-instruct embeddings with its calibrated thresholds, recall keeps answers and drops unrelated memories") {
        val fx = Json.parseToJsonElement(javaClass.getResource("/e5-instruct-recall-fixture.json")!!.readText()).jsonObject
        fun vecs(key: String) = fx.getValue(key).jsonArray.map { v -> v.jsonArray.map { it.jsonPrimitive.float }.toFloatArray() }
        val queries = fx.getValue("queries").jsonArray.map { it.jsonPrimitive.content }
        val texts = fx.getValue("memories").jsonArray.map { it.jsonPrimitive.content }
        val (q, m) = vecs("q") to vecs("m")
        val store = PalaceStore(tempdir().toPath())
        texts.forEachIndexed { i, text ->
            // Index 7 is a health fact: SENSITIVE.
            val sens = if (i == 7) Sensitivity.SENSITIVE else Sensitivity.PERSONAL
            store.upsertMemory(Memory("m$i", text, Room.KNOWLEDGE, 0.8, SalienceSignals(0.0, 0.0, 0.0, 0.0, 1.0),
                sens, Provenance.USER_DIRECT, 0L, 0L, "s"))
            store.putEmbedding("m$i", "multilingual-e5-large-instruct", m[i])
        }
        val walker = PalaceWalker(store, UserProfile(store), fake, JanesPalaceConfig(neighborsPerHit = 0).forEmbedder("multilingual-e5-large-instruct"))
        val recalled = queries.indices.map { i ->
            walker.walk(RecallQuery("s1", queries[i], DAY), q[i])?.memoryIds.orEmpty().toSet()
        }
        // Same texts as the nomic case; e5 scores everything ~0.3 higher, so nomic's floors would filter nothing.
        // Calibrated (EmbedderCalibration.kt): 11 of 12 answers and 13 unrelated on 2026-12-19, vs >= 10 and 18 on nomic.
        queries.indices.count { i -> "m$i" in recalled[i] } shouldBeGreaterThanOrEqual 11
        queries.indices.sumOf { i -> recalled[i].count { it != "m$i" } } shouldBeLessThanOrEqual 15
        queries.indices.filter { i -> "m7" in recalled[i] } shouldBe listOf(7)
    }

    // Review finding: the relative floor was capped at the best match over ALL memories. When that best match
    // was SENSITIVE and failed its own stricter floor, ordinary memories were capped at a score none reached.
    test("a sensitive best match that fails its floor does not empty ordinary recall") {
        val store = PalaceStore(tempdir().toPath())
        fun add(id: String, sem: Double, sens: Sensitivity) {
            store.upsertMemory(Memory(id, "memory $id", Room.KNOWLEDGE, 0.8, SalienceSignals(0.0, 0.0, 0.0, 0.0, 1.0),
                sens, Provenance.USER_DIRECT, 0L, 0L, "s"))
            store.putEmbedding(id, "unit", floatArrayOf(sem.toFloat(), kotlin.math.sqrt(1 - sem * sem).toFloat(), 0f))
        }
        repeat(8) { add("o$it", 0.50, Sensitivity.PERSONAL) }   // ordinary: all at the median
        add("health", 0.55, Sensitivity.SENSITIVE)              // best match, below median + 0.12
        val walker = PalaceWalker(store, UserProfile(store), fake, JanesPalaceConfig(neighborsPerHit = 0))
        val ids = walker.walk(RecallQuery("s1", "q", DAY), floatArrayOf(1f, 0f, 0f))!!.memoryIds
        ("o0" in ids) shouldBe true
        ("health" in ids) shouldBe false
    }

    test("relevant memory is rendered with room, salience, and age; recall is logged") {
        val r = Rig()
        r.add("mem_1", "dentist appointment thursday fourteen hundred", Room.TASKS)
        val block = r.walk("when is the dentist appointment")!!
        block.rendered shouldContain "<memory_context>"
        block.rendered shouldContain "dentist appointment"
        block.rendered shouldContain "[tasks"
        block.memoryIds shouldBe listOf("mem_1")
        r.store.recallsSince(0L).single().memoryId shouldBe "mem_1"
    }

    test("irrelevant palace yields null (honest non-recall)") {
        val r = Rig()
        r.add("mem_1", "kitchen renovation contractor quote")
        r.walk("what is the capital of France") shouldBe null
    }

    test("VERIFY marker on stale memories (older than half the room half-life) and THIRD_PARTY") {
        val r = Rig()
        r.add("mem_old", "project deadline end of month reported", Room.EPISODES, at = 0L)
        r.add("mem_tp", "colleague said meeting project deadline moved", Room.EPISODES,
            at = 2 * DAY, provenance = Provenance.THIRD_PARTY)
        // now = 2 days: mem_old is 2d old > 36h (half of 72h) → VERIFY; mem_tp fresh but THIRD_PARTY → VERIFY
        val block = r.walk("what about the project deadline", nowMs = 2 * DAY)!!
        val lines = block.rendered.lines().filter { it.contains("deadline") }
        lines.all { it.contains("VERIFY") } shouldBe true
    }

    test("superseded and soft-deleted memories never surface") {
        val r = Rig()
        val old = r.add("mem_a", "meeting thursday planning session")
        r.store.upsertMemory(old.copy(supersededBy = "mem_b"))
        val dead = r.add("mem_c", "meeting friday planning session")
        r.store.upsertMemory(dead.copy(softDeletedAt = 1L))
        r.walk("when is the planning meeting") shouldBe null
    }

    test("SENSITIVE surfaces only as direct hit, never via expansion; access is audited") {
        val r = Rig()
        r.add("mem_h", "user diagnosed with hypertension condition", sensitivity = Sensitivity.SENSITIVE)
        r.add("mem_n", "user bought running shoes for marathon training")
        r.store.upsertEdge(CausalEdge("mem_h", "mem_n", "health"))
        // Direct topical query → sensitive memory appears + audit line written.
        val direct = r.walk("how is my hypertension condition")!!
        direct.rendered shouldContain "hypertension"
        (r.store.recallsSince(0L).isNotEmpty()) shouldBe true
        // Query hitting only the neighbor → sensitive memory must NOT ride along the edge.
        val indirect = r.walk("running shoes marathon training")!!
        indirect.rendered shouldNotContain "hypertension"
    }

    test("RESTRICTED requires a higher direct-hit bar than SENSITIVE, and never rides along expansion") {
        val r = Rig()
        r.add("mem_r", "user disclosed extramarital affair with coworker in strict confidence",
            sensitivity = Sensitivity.RESTRICTED)
        r.add("mem_n", "user bought running shoes for marathon training")
        r.store.upsertEdge(CausalEdge("mem_r", "mem_n", "personal"))
        // High-similarity re-raise clears restrictedFloor (0.55) → direct hit, audited.
        val direct = r.walk("coworker affair confidence")!!
        direct.rendered shouldContain "affair"
        (r.store.recallsSince(0L).isNotEmpty()) shouldBe true
        // Moderate similarity clears sensitiveFloor (0.35) — enough for a SENSITIVE memory,
        // not enough for RESTRICTED's stricter floor — so the memory must not surface.
        val moderate = r.walk("what did I say about the affair in confidence")
        (moderate == null || !moderate.rendered.contains("affair")) shouldBe true
        // Query hitting only the linked neighbor → RESTRICTED memory must not ride along the edge.
        val indirect = r.walk("running shoes marathon training")!!
        indirect.rendered shouldNotContain "affair"
    }

    test("narrative expansion renders the causal thread for a direct hit") {
        val r = Rig()
        r.add("mem_1", "user changed jobs to new company", Room.EPISODES)
        r.add("mem_2", "family moving to plovdiv because of the job", Room.EPISODES)
        r.add("mem_3", "searching schools in plovdiv for emma", Room.EPISODES)
        r.store.upsertEdge(CausalEdge("mem_1", "mem_2", "relocation"))
        r.store.upsertEdge(CausalEdge("mem_2", "mem_3", "relocation"))
        val block = r.walk("tell me about the plovdiv move")!!
        block.rendered shouldContain "relocation"
        block.rendered shouldContain "->"
    }

    test("profile-only recall: an empty palace still surfaces a confirmed profile attribute") {
        val r = Rig()
        r.profile.observeEvidence("diet.preference", "vegetarian", "mem_x", 0L)
        r.profile.confirm("diet.preference")
        val block = r.walk("what should I cook for dinner tonight")!!
        block.rendered shouldContain "user_profile"
        block.rendered shouldContain "diet.preference"
        block.memoryIds shouldBe emptyList()
    }

    test("profile view appears above memories; resonance boosts profile-linked memories") {
        val r = Rig()
        r.profile.observeEvidence("family.daughter.name", "emma school", "mem_x", 0L)
        r.profile.confirm("family.daughter.name")
        r.add("mem_1", "emma school enrollment forms due", Room.TASKS)
        val block = r.walk("school enrollment forms")!!
        block.rendered shouldContain "user_profile"
        block.rendered shouldContain "family.daughter.name"
    }

    test("injection cap and last-recall explanation") {
        val r = Rig()
        repeat(20) { i -> r.add("mem_$i", "grocery list item number $i shopping") }
        val block = r.walk("grocery shopping list")!!
        (block.memoryIds.size <= r.config.injectionCap) shouldBe true
        r.store.readLastRecall()!! shouldContain "grocery"
    }

    test("HIGH-worth memory outranks an otherwise-equal MIXED one, both direct hits") {
        val r = Rig()
        val a = r.add("mem_a", "quarterly budget review meeting notes", Room.TASKS, salience = 0.5, at = 0L)
        val b = r.add("mem_b", "quarterly budget review meeting notes", Room.TASKS, salience = 0.5, at = 0L)
        r.store.upsertMemory(a.copy(hitsPositive = 8, hitsNegative = 2)) // HIGH: 0.80 > 0.60
        r.store.upsertMemory(b.copy(hitsPositive = 5, hitsNegative = 5)) // MIXED: 0.50
        val block = r.walk("quarterly budget review", nowMs = 0L)!!
        // Both are near-identical text/salience/age, so worth alone should decide the ordering.
        block.memoryIds.first() shouldBe "mem_a"
    }

    test("LOW-worth memory can drop out of the injection cap in favor of a MIXED one") {
        val r = Rig()
        val a = r.add("mem_a", "quarterly budget review meeting notes", Room.TASKS, salience = 0.5, at = 0L)
        val b = r.add("mem_b", "quarterly budget review meeting notes", Room.TASKS, salience = 0.5, at = 0L)
        r.store.upsertMemory(a.copy(hitsPositive = 2, hitsNegative = 8)) // LOW: 0.20 < 0.40
        r.store.upsertMemory(b.copy(hitsPositive = 5, hitsNegative = 5)) // MIXED: 0.50
        val block = r.walk("quarterly budget review", nowMs = 0L)!!
        block.memoryIds.first() shouldBe "mem_b"
    }

    test("memory text containing % renders without crashing") {
        val r = Rig()
        r.add("mem_1", "user got a 20% raise at work salary increase", Room.EPISODES)
        val block = r.walk("salary raise at work")!!
        block.rendered shouldContain "20% raise"
    }

    test("profile value containing % renders without crashing") {
        val r = Rig()
        r.profile.observeEvidence("work.schedule", "works 50% remote", "mem_x", 0L)
        r.profile.confirm("work.schedule")
        r.add("mem_1", "remote work schedule discussion with manager", Room.EPISODES)
        val block = r.walk("remote work schedule")!!
        block.rendered shouldContain "works 50% remote"
    }
})
