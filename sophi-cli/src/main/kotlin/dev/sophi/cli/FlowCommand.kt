package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import dev.sophi.artifacts.ArtifactMeta
import dev.sophi.artifacts.ArtifactStore
import dev.sophi.artifacts.Author
import dev.sophi.artifacts.Kind
import dev.sophi.artifacts.export.Imported
import dev.sophi.artifacts.export.downloadsDir
import dev.sophi.artifacts.export.fileBase
import dev.sophi.artifacts.export.freeFile
import dev.sophi.artifacts.export.fromBpmn
import dev.sophi.artifacts.export.toBpmn
import dev.sophi.artifacts.kinds.Checked
import dev.sophi.artifacts.kinds.Flow
import dev.sophi.artifacts.kinds.Kinds
import dev.sophi.artifacts.kinds.Link
import dev.sophi.artifacts.kinds.Start
import dev.sophi.artifacts.kinds.Step
import dev.sophi.artifacts.kinds.first
import dev.sophi.core.dryrun.ChangePlan
import dev.sophi.core.dryrun.PlanStatus
import dev.sophi.flows.Approvals
import dev.sophi.flows.Engine
import dev.sophi.flows.FlowEffects
import dev.sophi.flows.FlowRun
import dev.sophi.flows.FlowScheduler
import dev.sophi.flows.FlowTemplates
import dev.sophi.flows.GhStatus
import dev.sophi.flows.ghAdvice
import dev.sophi.flows.ghStatus
import dev.sophi.flows.RunStatus
import dev.sophi.flows.RunStore
import dev.sophi.flows.RuntimeEffects
import dev.sophi.artifacts.kinds.strings
import dev.sophi.flows.describe
import dev.sophi.flows.flowFromPlan
import dev.sophi.flows.flowHash
import dev.sophi.flows.flowsFrom
import dev.sophi.flows.pendingQuestion
import dev.sophi.schedule.store.TaskStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Where flows live under a SoPhi home (`~/.sophi`): the artifacts, runs, approvals and the schedule's tasks. */
internal class FlowHome(home: Path) {
    val artifacts = ArtifactStore(home.resolve("artifacts"))
    val runs = RunStore(home.resolve("flows").resolve("runs"))
    val approvals = Approvals(home.resolve("flows"))
    val tasks = TaskStore(home.resolve("schedule").resolve("tasks.json"))
    val flows = flowsFrom(artifacts)
    fun engine(effects: FlowEffects) = Engine(runs, flows, effects)
    fun scheduler(engine: Engine) = FlowScheduler(engine, artifacts, approvals, tasks)

    companion object {
        val DEFAULT: Path = Path.of(System.getProperty("user.home"), ".sophi")
    }
}

/** For commands that never run a step (stop). */
private object NoEffects : FlowEffects {
    override suspend fun agent(run: FlowRun, step: Step) = error("no runtime here")
    override suspend fun tool(run: FlowRun, step: Step) = error("no runtime here")
    override suspend fun ask(run: FlowRun, step: Step) {}
    override suspend fun judge(run: FlowRun, question: String) = Result.success(false)
    override fun now() = System.currentTimeMillis()
}

private val flowJson = Json { encodeDefaults = true; explicitNulls = false }

/** [flow] checked: its canonical source, or the problems. */
internal fun canonicalFlow(flow: Flow): Checked = Kinds.check(Kind.FLOW, flowJson.encodeToJsonElement(Flow.serializer(), flow), isDiagram = { false })

private fun startText(s: Start) = when (s.type) {
    "timer" -> "starts on a timer (${s.cron})"
    "watch" -> "starts when ${s.url} changes"
    else -> "starts by hand"
}

private fun branchText(from: Step, l: Link) = when {
    from.type == "parallel" -> "and"
    l.condition != null -> "if ${l.condition}"
    l.ask != null -> "if SoPhi says yes to \"${l.ask}\""
    l.default -> "otherwise"
    else -> "then"
}

/** A text outline: one line per step from the first, branches indented under their condition; a step seen before says "(above)". */
fun flowOutline(flow: Flow): String = buildString {
    appendLine("${flow.name}: ${startText(flow.start)}")
    val byId = flow.steps.associateBy { it.id }
    val seen = HashSet<String>()
    fun walk(id: String, indent: String) {
        var at: String? = id
        while (at != null) {
            val s = byId[at] ?: return
            if (!seen.add(s.id)) { appendLine("$indent→ [${s.type}] ${s.label} (above)"); return }
            appendLine("$indent→ [${s.type}] ${s.label}")
            s.onError?.let { appendLine("$indent    if it fails:"); walk(it, "$indent    ") }
            val out = flow.links.filter { it.from == s.id }
            at = when (out.size) {
                0 -> null
                1 -> out[0].to
                else -> { out.forEach { l -> appendLine("$indent    ${branchText(s, l)}:"); walk(l.to, "$indent    ") }; null }
            }
        }
    }
    flow.first()?.let { walk(it.id, "") }
}

/** `/flow save [name]`: the session's newest approved plan as a flow artifact. */
fun saveLastPlanAsFlow(plans: List<ChangePlan>, sessionId: String, store: ArtifactStore, name: String?): String {
    val plan = plans.filter { it.sessionId == sessionId && it.approvedAtMs != null && it.status != PlanStatus.CANCELLED }
        .maxByOrNull { it.approvedAtMs!! } ?: return "No approved plan in this chat yet. Approve one, then /flow save."
    val flow = flowFromPlan(plan, name?.takeIf { it.isNotBlank() } ?: plan.task.take(60).ifBlank { "Saved plan" })
    return when (val c = canonicalFlow(flow)) {
        is Checked.Invalid -> "Couldn't save it as a flow: ${c.problems.joinToString("; ")}"
        is Checked.Ok -> {
            val meta = store.create(Kind.FLOW, flow.name, sessionId, c.canonical, Author.SOPHI)
            "Saved flow ${meta.id} “${flow.name}” (${flow.steps.size - 1} tool steps). Approve it with: sophi flow approve ${meta.id}"
        }
    }
}

private val WHEN_RUN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

class FlowCommand(
    /** Tests pass their own; otherwise steps run through a SoPhi runtime built from the provider options. */
    private val effects: (() -> FlowEffects)? = null,
    private val chat: (args: List<String>, prompt: String) -> Unit = startChat,
    /** Whether the user's gh is ready, for templates that reach GitHub through it (tests pass their own). */
    private val gh: () -> GhStatus = { ghStatus() },
) : CliktCommand(name = "flow", help = "Flows: processes SoPhi runs step by step. " +
    "list, show <id>, new \"<describe>\", approve <id>, run <id>, runs [<id>], answer <run> <step> <answer>, stop <run>, " +
    "import <file.bpmn>, export <id> [--out], templates, from-template <name> [key=value ...]") {
    private val action by argument(help = "list, show, new, approve, run, runs, answer, stop, import, export, templates, from-template")
    private val rest by argument(help = "The flow id, run id, file or text the action takes").multiple()
    private val out by option("--out", help = "export: the file to write (default: a new file in your Downloads folder)")
    private val yes by option("--yes", help = "approve: don't ask").flag()
    private val homeOpt by option("--home", hidden = true, help = "SoPhi home (tests)")
    private val provider by ProviderOptions()

    private val home by lazy { FlowHome(homeOpt?.let { Path.of(it) } ?: FlowHome.DEFAULT) }

    private fun fail(text: String): Nothing { echo(text); throw ProgramResult(1) }
    private fun arg(i: Int, what: String) = rest.getOrNull(i) ?: fail("Say which $what: sophi flow $action <$what>")

    private fun flowMeta(id: String): ArtifactMeta = home.artifacts.get(id)?.takeIf { it.kind == Kind.FLOW } ?: fail("No flow $id.")

    /** The engine and scheduler, with steps running through SoPhi (built on first use: it needs a model). */
    private val live by lazy {
        val fx = effects?.invoke() ?: run {
            val runtime = exitOnBadPermissionRules {
                buildScheduleEngine(
                    provider.resolveAndWarn(), provider.apiKey, defaultScheduleDir(),
                    FlowHome.DEFAULT.resolve("sessions"), FlowHome.DEFAULT.resolve("agents"), null,
                    llmTimeoutSeconds = provider.timeoutSeconds, llmMaxRetries = provider.maxRetries,
                    mcpConfigPath = defaultScheduleMcpConfig(),
                    planFirst = savedPlanFirst().first.takeIf { it != dev.sophi.core.dryrun.PlanFirst.OFF } ?: dev.sophi.core.dryrun.PlanFirst.OUTSIDE,
                    trustReadOnlyHints = savedPlanFirst().second, reportsDir = savedReportsDir(),
                    onWarning = { echo(it) },
                )
            }.runtime
            RuntimeEffects(runtime, home.flows)
        }
        home.engine(fx).let { it to home.scheduler(it) }
    }

    private fun report(run: FlowRun) {
        echo(describe(run, home.flows(run.flowId, run.version).name))
        for (step in run.tokens.distinct()) {
            val (q, choices) = run.pendingQuestion(step) ?: continue
            echo("  $step: $q" + if (choices.isEmpty()) "" else " (${choices.joinToString(" / ")})")
            echo("  Answer with: sophi flow answer ${run.id} $step \"<answer>\"")
        }
    }

    override fun run() = runBlocking {
        when (action) {
            "list" -> {
                val flows = home.artifacts.list().filter { it.kind == Kind.FLOW }
                if (flows.isEmpty()) return@runBlocking echo("No flows yet. Try: sophi flow templates")
                for (m in flows) {
                    val start = runCatching { home.flows(m.id, m.latest).start.type }.getOrDefault("?")
                    val approved = home.approvals.approvedHash(m.id)?.let { "approved v${it.first}" } ?: "not approved"
                    echo("${m.id}  v${m.latest}  $start  ${m.title}  ($approved)")
                }
            }
            "show" -> {
                val m = flowMeta(arg(0, "flow"))
                echo(flowOutline(home.flows(m.id, m.latest)), trailingNewline = false)
            }
            "new" -> {
                val what = rest.joinToString(" ").ifBlank { fail("Say what the flow should do: sophi flow new \"<describe>\"") }
                chat(emptyList(), "Make a flow (flow_create; tool_search \"flow\" loads it) that does this: $what\n" +
                    "Use agent steps for work you decide as you go, a tool step only for one fixed tool call, a user step to ask me, " +
                    "and an exclusive gateway with one default link for every choice. Then tell me to approve it with: sophi flow approve <id>")
            }
            "approve" -> {
                val m = flowMeta(arg(0, "flow"))
                val v = home.artifacts.latest(m.id)!!
                val flow = home.flows(m.id, v.n)
                val tools = flow.steps.filter { it.type == "tool" }
                echo("Approving \"${m.title}\" version ${v.n} lets it run " +
                    if (tools.isEmpty()) "(it has no tool steps; agent steps ask as usual)." else "these tool steps exactly as written:")
                tools.forEach { s ->
                    val filled = s.args?.strings()?.any { dev.sophi.artifacts.kinds.STEP_VALUE.containsMatchIn(it) } == true
                    echo("  ${s.label}: ${s.tool} ${s.args ?: "{}"}" + if (filled) " (uses an earlier step's result, so it is checked again when it runs)" else "")
                }
                if (!yes) {
                    echo("Approve? [y/N] ", trailingNewline = false)
                    if (currentContext.terminal.readLineOrNull(false)?.trim()?.lowercase() !in setOf("y", "yes")) return@runBlocking echo("Not approved.")
                }
                home.approvals.approve(m.id, v.n, flowHash(v.source))
                home.scheduler(home.engine(NoEffects)).sync(m.id)
                echo("Approved version ${v.n}." + when (flow.start.type) {
                    "timer" -> " It runs on its timer while the scheduler is on (sophi schedule)."
                    "watch" -> " It runs when the page changes, checked hourly while the scheduler is on (sophi schedule)."
                    else -> " Run it with: sophi flow run ${m.id}"
                })
            }
            "run" -> {
                val m = flowMeta(arg(0, "flow"))
                val (engine, scheduler) = live
                engine.resumeAll()
                // Nobody is there to confirm a step's tool calls here, so the run is unattended, like a triggered one.
                val run = try { scheduler.fire(m.id, triggered = true) } catch (e: IllegalStateException) { fail("Can't run it: ${e.message}") }
                report(run)
            }
            "runs" -> {
                val runs = home.runs.list(rest.getOrNull(0))
                if (runs.isEmpty()) return@runBlocking echo("No runs yet.")
                for (r in runs) {
                    val title = home.artifacts.get(r.flowId)?.title ?: r.flowId
                    val at = Instant.ofEpochMilli(r.startedAtMs).atZone(ZoneId.systemDefault()).format(WHEN_RUN)
                    echo("${r.id}  ${r.status.name.lowercase().replace('_', ' ')}  $at  $title" + (r.error?.let { "  ($it)" } ?: ""))
                }
            }
            "answer" -> {
                val runId = arg(0, "run")
                val step = arg(1, "step")
                val answer = rest.drop(2).joinToString(" ").ifBlank { fail("Give an answer: sophi flow answer $runId $step \"<answer>\"") }
                val run = try { live.first.answer(runId, step, answer) } catch (e: IllegalArgumentException) { fail(e.message ?: "Can't answer that.") }
                    catch (e: IllegalStateException) { fail(e.message ?: "Can't answer that.") }
                report(run)
            }
            "stop" -> {
                val runId = arg(0, "run")
                val before = home.runs.load(runId) ?: fail("No run $runId.")
                if (before.status.finished) return@runBlocking echo("Run $runId is already ${before.status.name.lowercase()}.")
                home.engine(NoEffects).stop(runId)
                echo("Stopped run $runId.")
            }
            "import" -> {
                val file = userPath(arg(0, "file"))
                val xml = runCatching { Files.readString(file) }.getOrElse { fail("Can't read $file: ${it.message}") }
                when (val r = fromBpmn(xml)) {
                    is Imported.Refused -> fail("Can't import: ${r.unsupported.joinToString()}")
                    is Imported.Ok -> when (val c = canonicalFlow(r.flow)) {
                        is Checked.Invalid -> fail("Can't import it yet; fix this in the file first:\n- " + c.problems.joinToString("\n- "))
                        is Checked.Ok -> {
                            val meta = home.artifacts.create(Kind.FLOW, r.flow.name, null, c.canonical, Author.YOU)
                            echo("Imported flow ${meta.id} “${r.flow.name}”. Approve it with: sophi flow approve ${meta.id}")
                        }
                    }
                }
            }
            "export" -> {
                val m = flowMeta(arg(0, "flow"))
                val file = out?.let { userPath(it) }
                    ?: downloadsDir().also { Files.createDirectories(it) }.let { freeFile(it, fileBase(m.title, m.id), "bpmn") }
                Files.createDirectories(file.parent)
                Files.writeString(file, toBpmn(home.flows(m.id, m.latest)))
                echo("Saved $file")
            }
            "templates" -> FlowTemplates.names().forEach { echo(it) }
            "from-template" -> {
                val name = arg(0, "template")
                val raw = FlowTemplates.get(name) ?: fail("No template $name. These are: ${FlowTemplates.names().joinToString()}")
                val needs = FlowTemplates.paramsIn(raw)
                val given = rest.drop(1).associate { kv ->
                    val k = kv.substringBefore('=', "")
                    if (k !in needs) fail("$name takes ${needs.joinToString { "$it=<value>" }.ifEmpty { "no values" }}; \"$kv\" isn't one of them.")
                    k to kv.substringAfter('=').trim()
                }.mapValues { (k, v) ->
                    if (k != "folder") v
                    else userPath(v).also { if (!Files.isDirectory(it)) fail("$it isn't a folder. Give the folder of your clone of the project.") }.toString()
                }
                if (needs.any { it !in given }) fail("$name needs: sophi flow from-template $name ${needs.joinToString(" ") { "$it=<value>" }}")
                val text = try { FlowTemplates.fill(raw, given) } catch (e: IllegalArgumentException) { fail("Can't use that: ${e.message}") }
                val c = Kinds.check(Kind.FLOW, Json.parseToJsonElement(text), isDiagram = { false }) as Checked.Ok
                val flow = Kinds.flow(c.canonical)
                val meta = home.artifacts.create(Kind.FLOW, flow.name, null, c.canonical, Author.YOU)
                echo("Created flow ${meta.id} “${flow.name}”. See it with: sophi flow show ${meta.id}; approve it with: sophi flow approve ${meta.id}")
                if (raw.contains("gh auth status")) ghAdvice(System.getProperty("os.name").orEmpty(), gh())?.let { echo(it) }
            }
            else -> fail("Unknown action $action. Try: list, show, new, approve, run, runs, answer, stop, import, export, templates, from-template")
        }
    }
}
