package dev.sophi.flows

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import java.nio.file.Files

class RunStoreTest : FunSpec({
    fun run(id: String, flow: String = "art-00000001", status: RunStatus = RunStatus.RUNNING, at: Long = 1) =
        FlowRun(id, flow, 1, "h", at, status, listOf("a"), emptyMap(), 0)

    test("save then load gives the run back; unknown and unsafe ids give null") {
        val s = RunStore(tempdir().toPath())
        s.save(run("run-00000001"))
        s.load("run-00000001") shouldBe run("run-00000001")
        s.load("run-00000002") shouldBe null
        s.load("../../etc/passwd") shouldBe null
    }

    test("writes are atomic: a save leaves only the run file, and a half-written temp file is ignored") {
        val dir = tempdir().toPath()
        val s = RunStore(dir)
        s.save(run("run-00000001"))
        s.save(run("run-00000001", status = RunStatus.DONE))
        Files.list(dir).use { it.map { p -> p.fileName.toString() }.toList() } shouldContainExactly listOf("run-00000001.json")
        Files.writeString(dir.resolve("run-00000002.json.tmp"), "{\"id\":\"run-0000")
        s.list().map { it.id } shouldBe listOf("run-00000001")
        s.load("run-00000001")!!.status shouldBe RunStatus.DONE
    }

    test("list is newest first and filters by flow; unfinished leaves out finished runs") {
        val s = RunStore(tempdir().toPath())
        s.save(run("run-00000001", at = 1))
        s.save(run("run-00000002", flow = "art-00000002", at = 2, status = RunStatus.WAITING_FOR_YOU))
        s.save(run("run-00000003", at = 3, status = RunStatus.DONE))
        s.list().map { it.id } shouldBe listOf("run-00000003", "run-00000002", "run-00000001")
        s.list("art-00000001").map { it.id } shouldBe listOf("run-00000003", "run-00000001")
        s.unfinished().map { it.id } shouldBe listOf("run-00000002", "run-00000001")
    }
})
