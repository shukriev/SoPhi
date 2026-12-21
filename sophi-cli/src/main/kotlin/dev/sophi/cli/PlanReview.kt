package dev.sophi.cli

import dev.sophi.core.dryrun.ChangePlan
import dev.sophi.core.dryrun.PLAN_TOOL_SERVER_SEPARATOR
import dev.sophi.core.dryrun.PlanStep
import dev.sophi.core.dryrun.StepResult
import dev.sophi.sdk.SophiRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** What the user decided about a plan; [dropped] are step numbers left out. */
internal sealed interface PlanChoice {
    data class Approve(val dropped: Set<Int>) : PlanChoice
    data class RunAt(val atMs: Long, val dropped: Set<Int>) : PlanChoice
    object Save : PlanChoice
    object Cancel : PlanChoice
}

private const val VALUE_CUT = 40

/** `okta__deactivate_user` → `okta deactivate_user`; a built-in tool is `local <name>`. */
private fun systemAndTool(tool: String): Pair<String, String> =
    if (PLAN_TOOL_SERVER_SEPARATOR in tool) tool.substringBefore(PLAN_TOOL_SERVER_SEPARATOR) to tool.substringAfter(PLAN_TOOL_SERVER_SEPARATOR)
    else "local" to tool

/** A runbook arg that is exactly one `{{sN.path}}` (core's placeholder syntax, inner spaces allowed): `k ← step N path`. Anything else is shown as written. */
private val STEP_REF = Regex("""\{\{\s*s(\d+)((?:[.\[][^{}]*)?)\s*}}""")

private fun argsLine(args: String, full: Boolean, mask: (String) -> String, runbook: Boolean = false): String {
    val obj = runCatching { Json.parseToJsonElement(args) as? JsonObject }.getOrNull() ?: return args
    return obj.entries.joinToString(" ") { (k, v) ->
        val text = mask((v as? JsonPrimitive)?.content ?: v.toString()) // mask first: a secret cut to VALUE_CUT would no longer match
        val ref = if (runbook && v is JsonPrimitive && v.isString) STEP_REF.matchEntire(text.trim()) else null
        if (ref != null) "$k ← step ${ref.groupValues[1]} ${ref.groupValues[2].trim().removePrefix(".")}".trimEnd()
        else "$k=" + if (full || text.length <= VALUE_CUT) text else text.take(VALUE_CUT) + "…"
    }
}

private const val COL_CAP = 24

/** Widths of the system and tool columns: the longest in the plan, at most [COL_CAP]; a longer name is printed whole and runs past its column. */
private fun columns(plan: ChangePlan): Pair<Int, Int> {
    val st = plan.steps.map { systemAndTool(it.tool) }
    return minOf(COL_CAP, st.maxOfOrNull { it.first.length } ?: 0) to minOf(COL_CAP, st.maxOfOrNull { it.second.length } ?: 0)
}

private fun stepRow(plan: ChangePlan, s: PlanStep, mask: (String) -> String, full: Boolean, dropped: Set<Int>): String {
    val (sw, tw) = columns(plan)
    val (system, tool) = systemAndTool(s.tool)
    return modelLine(mask("${s.n}  ${system.padEnd(sw)}  ${tool.padEnd(tw)}  ${argsLine(s.args, full, mask, plan.runbook != null)}".trimEnd())) +
        (if (s.allowedByRule) paint(Role.F, " (allowed by your rule)") else "") + (if (s.n in dropped) paint(Role.F, " (dropped)") else "")
}

/** What a multi-step plan's keys do; printed again when a key matches none of them. */
const val PLAN_KEYS = "A approve · B arguments · C 2,3 drops · D cancel · t 18:00 · s saves"

const val PLAN_HINT = "t 18:00 runs it later · s saves it for later"

internal fun renderPlan(plan: ChangePlan, mask: (String) -> String, full: Boolean = false, dropped: Set<Int> = emptySet(), prompt: Boolean = true): String {
    val systems = plan.steps.map { systemAndTool(it.tool).first }.distinct().size
    val n = plan.steps.size
    val title = "Plan first · $n change${if (n == 1) "" else "s"} in $systems system${if (systems == 1) "" else "s"}${if (!prompt) "" else if (n == 1) " waits for you" else " wait for you"}"
    val options = if (!prompt) emptyList() else if (n == 1) listOf(Option('A', "Approve"), Option('B', "Save for later"), Option('C', "Cancel"))
    else listOf(Option('A', "Approve all"), Option('B', "View arguments"), Option('C', "Drop steps…"), Option('D', "Cancel"))
    val ref = plan.runbook?.let { " · runbook " + dev.sophi.core.tools.oneLine(mask(it)).replace('@', ' ').replace(Regex(" (\\d+)$"), " v$1") }.orEmpty()
    val notes = plan.notes.map { n -> cut(modelLine(mask(n)).trim(), rowWidth() - 2).let { paint(Role.WARN, it.substringBefore(' ')) + (if (' ' in it) paint(Role.M, " " + it.substringAfter(' ')) else "") } }
    return needsYou(title + ref, plan.steps.map { stepRow(plan, it, mask, full, dropped) } + notes, options, if (n == 1 || !prompt) "" else PLAN_HINT)
}

/** The muted line after a done plan that no runbook made. */
internal fun saveHint(planId: String) = "Save it to run again: /runbooks save $planId <name> <input>=<value>"

/** The lookups a plan-first turn ran on their server's word alone, when it changed nothing. */
internal fun hintedReadsLine(reads: List<dev.sophi.core.dryrun.PlanRead>): String =
    "Ran without asking (its server says read-only): " + reads.map { systemAndTool(it.tool) }.distinct().joinToString(", ") { (s, t) -> "$s $t" }

private val DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

/** `HH:mm` (today, or tomorrow once that's past) or `yyyy-MM-dd HH:mm`, in [zone]; null if neither. */
internal fun parseRunAt(text: String, nowMs: Long, zone: ZoneId): Long? {
    val t = text.trim()
    runCatching { return LocalDateTime.parse(t, DATE_TIME).atZone(zone).toInstant().toEpochMilli() }
    val time = runCatching { LocalTime.parse(t) }.getOrNull() ?: return null
    val today = LocalDate.ofInstant(java.time.Instant.ofEpochMilli(nowMs), zone)
    val at = today.atTime(time).atZone(zone).toInstant().toEpochMilli()
    return if (at > nowMs) at else today.plusDays(1).atTime(time).atZone(zone).toInstant().toEpochMilli()
}

private val STEP_READ = Regex("""\{\{\s*s(\d+)""")

/** Why dropping [gone] would leave a kept step failing (it reads a dropped step's result through {{sN…}}), or null. */
private fun readsDropped(plan: ChangePlan, gone: Set<Int>): String? =
    plan.steps.filter { it.n !in gone }.firstNotNullOfOrNull { k ->
        STEP_READ.findAll(k.args).map { it.groupValues[1].toInt() }.firstOrNull { it in gone }?.let { "Step ${k.n} reads step $it's result: drop ${k.n} too, or keep $it." }
    }

/** Shows [plan] and reads the user's decision, line by line. No answer (end of input) keeps the plan saved. */
internal suspend fun reviewPlan(
    plan: ChangePlan, input: InputSource, output: (String) -> Unit, mask: (String) -> String,
    nowMs: () -> Long = System::currentTimeMillis, zone: ZoneId = ZoneId.systemDefault(),
    width: Int = rowWidth(),
): PlanChoice {
    plan.reads.forEach { r ->
        val (system, tool) = systemAndTool(r.tool)
        output(toolRow(modelLine("$system $tool"), "{}", mask(r.result), false, 0, if (r.viaHint) "read-only per server" else "read-only, ran at once", width))
    }
    output(renderPlan(plan, mask))
    if (plan.steps.size == 1) {
        return when (input.readLine()?.trim()?.lowercase()) {
            "a", "y", "yes" -> PlanChoice.Approve(emptySet())
            "c", "n", "no", "d" -> PlanChoice.Cancel
            else -> PlanChoice.Save // b, s, anything else, end of input
        }
    }
    var dropped = emptySet<Int>()
    var full = false
    while (true) {
        val line = input.readLine()?.trim() ?: return PlanChoice.Save
        val (cmd, rest) = line.substringBefore(' ').lowercase() to line.substringAfter(' ', "").trim()
        when (cmd) {
            "a" -> return PlanChoice.Approve(dropped)
            "s" -> return PlanChoice.Save
            "n" -> return PlanChoice.Cancel
            "b", "v" -> { full = !full; output(renderPlan(plan, mask, full, dropped)) }
            "c", "d" -> {
                val wanted = rest.split(',', ' ').mapNotNull { it.trim().toIntOrNull() }.filter { n -> plan.steps.any { it.n == n } }.toSet()
                val blocked = if (wanted.isEmpty()) null else readsDropped(plan, dropped + wanted)
                when {
                    blocked != null -> output(blocked)
                    wanted.isNotEmpty() -> {
                        dropped = dropped + wanted
                        if (dropped.size == plan.steps.size) { output("That drops every step — nothing would run."); dropped = dropped - wanted }
                        output(renderPlan(plan, mask, full, dropped))
                    }
                    cmd == "d" && rest.isEmpty() -> return PlanChoice.Cancel
                    else -> output("Which steps? For example: c 2,3")
                }
            }
            "t" -> parseRunAt(rest, nowMs(), zone)?.let { return PlanChoice.RunAt(it, dropped) }
                ?: output("When? HH:mm (today, or tomorrow if that's past) or yyyy-MM-dd HH:mm")
            else -> output(PLAN_KEYS)
        }
    }
}

/** The row width: min(terminal, 112); a pipe has no terminal width, so it gets the full 112 rather than the 80 fallback. */
private fun rowWidth(): Int = runCatching { com.github.ajalt.mordant.terminal.Terminal().info.let { if (it.outputInteractive) consoleWidth(it.width) else null } }.getOrNull() ?: consoleWidth(Int.MAX_VALUE)

/** One result row, at most [width] wide: a long message is cut, the system and tool columns stay whole. */
internal fun resultLine(plan: ChangePlan, r: StepResult, width: Int = rowWidth(), mask: (String) -> String = { it }): String {
    val (sw, tw) = columns(plan)
    val (system, tool) = plan.steps.firstOrNull { it.n == r.n }?.let { systemAndTool(it.tool) } ?: ("" to "")
    val cols = "${modelLine(system).padEnd(sw)}  ${modelLine(tool).padEnd(tw)}"
    return when (r.outcome) {
        "ok" -> paint(Role.OK, "✓") + " $cols  " + paint(Role.F, "done")
        "error" -> paint(Role.DEL, "✗ $cols  " + cut(modelLine(mask(r.result.removePrefix("Error: "))), (width - plainWidth("✗ $cols  ")).coerceAtLeast(0)))
        "cancelled" -> paint(Role.M, "? $cols  stopped mid-call, it may have run")
        else -> paint(Role.F, "· $cols  not run")
    }
}

/** The last line of a run: how many of the plan's changes are done. */
internal fun planSummary(p: ChangePlan): String =
    paint(Role.F, "${p.results.count { it.outcome == "ok" }} of ${p.results.size} changes done · each one is in the audit log")

/** Carries out [choice]: approve and replay (ESC stops it), schedule, keep, or cancel. */
internal suspend fun applyPlanChoice(
    runtime: SophiRuntime, plan: ChangePlan, choice: PlanChoice, input: InputSource, output: (String) -> Unit,
    session: dev.sophi.core.session.AgentSession? = null, width: Int = rowWidth(),
) {
    when (choice) {
        is PlanChoice.Approve -> {
            runtime.approvePlan(plan.id, choice.dropped)
            runApprovedPlan(runtime, plan.id, input, output, session)
        }
        is PlanChoice.RunAt -> {
            runtime.approvePlan(plan.id, choice.dropped)
            runtime.schedulePlan(plan.id, choice.atMs)
            val at = java.time.Instant.ofEpochMilli(choice.atMs).atZone(ZoneId.systemDefault()).format(DATE_TIME)
            val show = " sophi plans show ${plan.id}"
            output(paint(Role.F, cut("Scheduled for $at — runs if `sophi schedule daemon` (or the launchd job) is running.", (width - show.length).coerceAtLeast(0)) + show))
        }
        PlanChoice.Save -> output(paint(Role.F, "Saved: sophi plans show ${plan.id}"))
        PlanChoice.Cancel -> { runtime.cancelPlan(plan.id); output(paint(Role.F, "Cancelled; nothing ran.")) }
    }
}

/** Replays an approved plan, one line per step; ESC stops it. The outcome note goes on [session] when given. */
internal suspend fun runApprovedPlan(
    runtime: SophiRuntime, id: String, input: InputSource, output: (String) -> Unit, session: dev.sophi.core.session.AgentSession? = null,
) = supervisorScope { // a refused plan surfaces at await, instead of cancelling this scope
    val plan = runtime.plan(id) ?: return@supervisorScope output("No plan $id")
    val width = rowWidth()
    val run = async { runtime.runPlan(id, session) { output(resultLine(plan, it, width, runtime::maskSecrets)) } }
    val esc = launch { input.awaitEsc(); run.cancel() }
    try {
        val done = run.await()
        done.results.filter { it.outcome == "not-run" }.forEach { output(resultLine(done, it, width, runtime::maskSecrets)) }
        output(planSummary(done))
    } catch (e: CancellationException) {
        if (!run.isCancelled) throw e
        output("Stopped. What ran: sophi plans show $id")
        runtime.plan(id)?.let { p -> // the replayer saved the in-flight step as cancelled and the rest as not-run
            p.results.filter { it.outcome == "cancelled" || it.outcome == "not-run" }.forEach { output(resultLine(p, it, width, runtime::maskSecrets)) }
            output(planSummary(p))
        }
    } catch (e: Exception) {
        output("Couldn't run the plan: ${e.message}")
    } finally {
        esc.cancel()
    }
}

/** Plan-first for the REPL: a chat turn's plan is reviewed after it; host loops (/goal, /plan) also scope their run. */
class PlanFirstHost internal constructor(private val runtime: SophiRuntime, internal val input: InputSource, private val statusBar: StatusBar? = null, internal val output: (String) -> Unit) {
    suspend fun <T> scope(sessionId: String, task: String, block: suspend () -> T): Pair<T, ChangePlan?> =
        runtime.planFirstScope(sessionId, task, block)

    /** `/plans [list] | show|approve|run|cancel <id>`. */
    suspend fun command(action: String?, id: String?) {
        plansAction(action, id, runtime, input, output)
        if (id != null && (action == "approve" || action == "run")) hintIfDone(id)
    }

    /** The muted save hint, once a plan that no runbook made ends `done` (the REPL's `review` and `/plans approve|run`; the CLI's `sophi plans` has none). */
    private fun hintIfDone(id: String) {
        runtime.plan(id)?.takeIf { it.runbook == null && it.status == dev.sophi.core.dryrun.PlanStatus.DONE }?.let { output(paint(Role.F, saveHint(id))) }
    }

    /** `/run <name> k=v …`: prepares the runbook's plan in [session] and reviews it; a stop prints [stopLines]. */
    suspend fun runbook(name: String, inputs: Map<String, String>, session: dev.sophi.core.session.AgentSession?) {
        runAction(runtime, name, inputs, interactive = true, input, output, session, this)
    }

    /** `/runbooks …`; `save <name> k=v` without a plan id takes this session's newest plan. */
    fun runbooks(words: List<String>, sessionId: String?) {
        val newest = runtime.plans().filter { it.sessionId == sessionId && it.runbook == null }.maxByOrNull { it.createdAtMs }
        runbooksAction(words, runtime, newest?.id, output, repl = true)
    }

    /** Shows [plan] and carries out the choice; a replay's outcome is noted on [session], the host's live one. */
    suspend fun review(plan: ChangePlan, session: dev.sophi.core.session.AgentSession? = null) {
        try {
            statusBar.asking("plan", restore = true) {
                applyPlanChoice(runtime, plan, reviewPlan(plan, input, output, runtime::maskSecrets), input, output, session)
            }
            hintIfDone(plan.id)
        } catch (e: IllegalStateException) {
            output(e.message ?: "That plan can't be changed now") // e.g. approved or cancelled elsewhere meanwhile
        } catch (e: IllegalArgumentException) {
            output(e.message ?: "That plan can't be approved like that")
        }
    }
}
