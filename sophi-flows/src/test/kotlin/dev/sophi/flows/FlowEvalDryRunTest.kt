package dev.sophi.flows

import dev.sophi.artifacts.ArtifactStore
import dev.sophi.artifacts.Kind
import dev.sophi.artifacts.kinds.Checked
import dev.sophi.artifacts.kinds.Kinds
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.nio.file.Path

/**
 * The flow eval's run check (evals/playbook art-f*): every flow in FLOW_EVAL_DIR (an artifacts folder, or a folder of
 * them) runs to the end with fake tools. Agent and tool steps succeed, user steps get their first choice (or "ok"),
 * waits are skipped, asks say no. Prints one line per flow. Does nothing when FLOW_EVAL_DIR is unset.
 */
class FlowEvalDryRunTest : FunSpec({
    val dir = System.getenv("FLOW_EVAL_DIR")
    test("flows in FLOW_EVAL_DIR run to DONE with fake tools").config(enabled = dir != null) {
        val roots = java.io.File(dir!!).walkTopDown().filter { it.name == "artifact.json" }.map { it.parentFile.parentFile.toPath() }.distinct()
        for (root in roots) for (meta in ArtifactStore(root).list().filter { it.kind == Kind.FLOW }) {
            val source = ArtifactStore(root).latest(meta.id)!!.source
            val valid = Kinds.check(Kind.FLOW, Json.parseToJsonElement(source), isDiagram = { false })
            if (valid is Checked.Invalid) { println("FLOW-EVAL ${root.parent?.parent?.fileName} ${meta.id} INVALID ${valid.problems}"); continue }
            val fx = FakeEffects()
            val engine = Engine(RunStore(tempdir().toPath()), { _, _ -> Kinds.flow(source) }, fx)
            var run = runBlocking { engine.advance(engine.start(meta.id, meta.latest, "h").id) }
            var rounds = 0
            while (!run.status.finished && rounds++ < 50) {
                run = runBlocking {
                    val asked = run.tokens.firstNotNullOfOrNull { s -> run.pendingQuestion(s)?.let { s to it } }
                    if (asked != null) engine.answer(run.id, asked.first, asked.second.second.firstOrNull() ?: "ok")
                    else { fx.clock = (run.waitingUntilMs.values.maxOrNull() ?: fx.clock) + 1; engine.advance(run.id) }
                }
            }
            println("FLOW-EVAL ${root.parent?.parent?.fileName} ${meta.id} ${run.status} steps=${run.stepsTaken} ${run.error ?: ""} :: ${meta.title}")
        }
    }
})
