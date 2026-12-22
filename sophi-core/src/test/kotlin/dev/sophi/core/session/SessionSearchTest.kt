package dev.sophi.core.session

import dev.sophi.core.audit.ActorContext
import dev.sophi.core.credentials.SecretMask
import dev.sophi.core.reports.ReportStore
import dev.sophi.core.tools.SessionSearchTool
import dev.sophi.core.tools.formatSessionHits
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText

class SessionSearchTest : FunSpec({
    lateinit var dir: java.nio.file.Path
    lateinit var manager: FileSessionManager

    beforeTest {
        dir = createTempDirectory("sophi-search-test")
        manager = FileSessionManager(dir)
    }

    fun saved(id: String, title: String?, mtime: Long, vararg turns: Pair<EntryRole, String>) {
        val s = AgentSession(id, title = title)
        turns.forEach { (role, text) -> s.append(role, text) }
        manager.save(s)
        Files.setLastModifiedTime(dir.resolve("$id.jsonl"), FileTime.fromMillis(mtime))
    }

    test("every term, any case, newest session first, with title and a snippet") {
        saved("old", "Old chat", 1_000, EntryRole.USER to "We picked Postgres for the ledger.")
        saved("new", "New chat", 2_000, EntryRole.ASSISTANT to "Decision: POSTGRES stays, the ledger moves next week.")
        saved("other", null, 3_000, EntryRole.USER to "postgres only, nothing else")

        val hits = searchSessions(manager, "postgres Ledger")
        hits.map { it.sessionId } shouldBe listOf("new", "old")
        hits[0].title shouldBe "New chat"
        hits[0].snippet shouldContain "POSTGRES stays"
    }

    test("skips the given session, system prompts, and stops at the limit") {
        saved("a", null, 1_000, EntryRole.USER to "kiwi")
        saved("b", null, 2_000, EntryRole.USER to "kiwi")
        saved("c", null, 3_000, EntryRole.SYSTEM to "kiwi")
        searchSessions(manager, "kiwi", skip = "b").map { it.sessionId } shouldBe listOf("a")
        searchSessions(manager, "kiwi", limit = 1).map { it.sessionId } shouldBe listOf("b")
    }

    test("secrets never come back, by pattern or by the mask, and don't match either") {
        val mask = SecretMask().apply { add("hunter2hunter2") }
        saved("s", null, 1_000, EntryRole.TOOL_RESULT to "deploy key ghp_abcdefghijklmnopqrstuvwxyz0123 and password hunter2hunter2 for deploy")
        val hit = searchSessions(manager, "deploy", mask = mask).single()
        hit.snippet shouldNotContain "ghp_abc"
        hit.snippet shouldNotContain "hunter2"
        searchSessions(manager, "ghp_abcdefghijklmnopqrstuvwxyz0123", mask = mask).shouldBeEmpty()
    }

    test("unreadable lines and odd file names are skipped, not fatal") {
        saved("good", null, 1_000, EntryRole.USER to "mango")
        dir.resolve("broken.jsonl").writeText("not json\n{\"half\":")
        dir.resolve("bad.name.jsonl").writeText("")
        searchSessions(manager, "mango").map { it.sessionId } shouldBe listOf("good")
    }

    test("the tool skips the current session and refuses a non-local actor") {
        saved("now", null, 2_000, EntryRole.USER to "papaya")
        saved("before", "Earlier", 1_000, EntryRole.USER to "papaya salad")
        val tool = SessionSearchTool(manager)
        val out = runBlocking { withContext(SessionIdContext("now")) { tool.execute("""{"query":"papaya"}""") } }
        out shouldContain "before"
        out shouldContain "Earlier"
        out shouldNotContain "now"
        runBlocking { tool.execute("""{"query":"  "}""") } shouldStartWith "Error:"
        val miss = runBlocking { tool.execute("""{"query":"zzz"}""") }
        miss shouldStartWith "No past sessions mention: zzz"
        miss shouldContain "skill" // seen live (gemma, playbook tool-5): an empty search ended the hunt for notes kept in a skill
        tool.description shouldContain "skill"
        runBlocking { withContext(ActorContext("bob")) { tool.execute("""{"query":"papaya"}""") } } shouldStartWith "Error:"
    }

    fun reportStore() = ReportStore(createTempDirectory("sophi-search-reports"))
    fun ReportStore.add(title: String, body: String) = save(title, "research", body, emptyList(), null, null)
    fun String.count(sub: String) = windowed(sub.length).count { it == sub }

    test("report hits come after session hits, within limit, masked and fenced") {
        saved("sess1", "Chat", 1_000, EntryRole.USER to "sqlite revisit later")
        val store = reportStore()
        store.add("Database choice", "We chose SQLite, revisit at 50k rows, token sk-ant-api03-abcdefghijklmnopqrstuvwxyz0123456789")
        val out = runBlocking { SessionSearchTool(manager, SecretMask(), store).execute("""{"query":"sqlite revisit","limit":8}""") }
        out.indexOf("sess1") shouldBeLessThan out.indexOf("report 2")
        out shouldContain "<tool_data source=\"reports\">"
        out shouldNotContain "sk-ant-api03"
        out shouldContain "(0 sources)"
        out shouldContain "read it: read_file "
        out shouldNotContain "To read a report"
    }

    test("many session hits still leave room for reports") {
        repeat(10) { saved("s$it", null, 1_000L + it, EntryRole.USER to "sqlite revisit $it") }
        val store = reportStore()
        repeat(3) { store.add("Report $it", "sqlite revisit $it") }
        val out = runBlocking { SessionSearchTool(manager, null, store).execute("""{"query":"sqlite revisit","limit":8}""") }
        out.count("  (1 match)") shouldBe 6
        out.count("  report ") shouldBe 2
    }

    test("one report hit takes one slot from the sessions") {
        repeat(10) { saved("s$it", null, 1_000L + it, EntryRole.USER to "sqlite revisit $it") }
        val store = reportStore()
        store.add("Only report", "sqlite revisit")
        val out = runBlocking { SessionSearchTool(manager, null, store).execute("""{"query":"sqlite revisit","limit":8}""") }
        out.count("  (1 match)") shouldBe 7
        out.count("  report ") shouldBe 1
    }

    test("a report alone answers; an unverified one says so") {
        val store = reportStore()
        store.save("Lonely", "research", "pear tart", emptyList(), null, null, verified = false)
        val out = runBlocking { SessionSearchTool(manager, null, store).execute("""{"query":"pear"}""") }
        out shouldContain "(0 sources) unverified"
        out shouldNotContain "No past sessions"
    }

    test("a report with one source says (1 source)") {
        val store = reportStore()
        store.save("Single", "research", "quince jam [1]", listOf(dev.sophi.core.reports.ReportSource(1, "memory:x")), null, null)
        runBlocking { SessionSearchTool(manager, null, store).execute("""{"query":"quince"}""") } shouldContain "(1 source)"
    }

    test("no ReportStore: output is exactly today's") {
        saved("sess1", "Chat", 1_000, EntryRole.USER to "sqlite revisit later")
        runBlocking { SessionSearchTool(manager).execute("""{"query":"sqlite revisit"}""") } shouldBe
            formatSessionHits(searchSessions(manager, "sqlite revisit", 8, null, null))
    }

    test("a secret in a report title is printed masked") {
        val store = reportStore()
        store.add("Key ghp_abcdefghijklmnopqrstuvwxyz0123 rotation", "rotate the deploy key")
        val out = runBlocking { SessionSearchTool(manager, null, store).execute("""{"query":"deploy"}""") }
        out shouldContain "rotation"
        out shouldNotContain "ghp_abc"
    }

    test("a report whose only match sits inside a secret does not use up the limit") {
        val store = reportStore()
        store.save("Older", "research", "the deploy plan", emptyList(), null, null, nowMs = 1_000)
        store.save("Newer", "research", "key ghp_deployabcdefghijklmnopqrstuvwxyz0123 here", emptyList(), null, null, nowMs = 2_000)
        searchReports(store, "deploy", 1).map { it.report.title } shouldBe listOf("Older")
    }

    test("the description mentions reports only when there is a store") {
        SessionSearchTool(manager).description shouldBe
            "Search past chat sessions for what was said or done, e.g. an earlier decision. " +
            "Every word of the query must appear in one message (any case). Returns the newest matching sessions with id, title, date and a snippet. " +
            "Notes or conventions the user wrote down for you are skills: check the `skill` tool first."
        SessionSearchTool(manager, null, reportStore()).description shouldContain "saved reports"
        SessionSearchTool(manager).parametersJson shouldContain "most sessions to return, 1-20 (default 8)"
        SessionSearchTool(manager, null, reportStore()).parametersJson shouldContain "most hits (sessions and reports) to return, 1-20 (default 8)"
    }
})
