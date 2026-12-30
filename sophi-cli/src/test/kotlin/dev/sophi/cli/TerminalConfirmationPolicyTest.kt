package dev.sophi.cli

import com.github.ajalt.mordant.terminal.Terminal
import com.github.ajalt.mordant.terminal.TerminalRecorder
import dev.sophi.core.audit.DecisionNotes
import dev.sophi.core.tools.ConfirmationRequest
import dev.sophi.core.tools.RiskLevel
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

class TerminalConfirmationPolicyTest : FunSpec({
    val bashRequest = ConfirmationRequest("c1", "bash", """{"command":"ls"}""", RiskLevel.DESTRUCTIVE)

    test("confirm() returns true for the single request when the answer is yes") {
        val policy = TerminalConfirmationPolicy(Terminal(), ScriptedInputSource(emptyList(), confirmAnswers = listOf(ConfirmAnswer.YES)))
        runBlocking { policy.confirm(listOf(bashRequest)) } shouldBe mapOf("c1" to true)
    }

    test("confirm() returns false for the single request when the answer is no") {
        val policy = TerminalConfirmationPolicy(Terminal(), ScriptedInputSource(emptyList(), confirmAnswers = listOf(ConfirmAnswer.NO)))
        runBlocking { policy.confirm(listOf(bashRequest)) } shouldBe mapOf("c1" to false)
    }

    test("confirm() returns false when there is no answer queued") {
        val policy = TerminalConfirmationPolicy(Terminal(), ScriptedInputSource(emptyList()))
        runBlocking { policy.confirm(listOf(bashRequest)) } shouldBe mapOf("c1" to false)
    }

    test("confirm() returns an empty map for an empty request list without prompting") {
        val policy = TerminalConfirmationPolicy(Terminal(), ScriptedInputSource(emptyList()))
        runBlocking { policy.confirm(emptyList()) } shouldBe emptyMap()
    }

    test("confirm() applies one allow-all answer to every request in a multi-call batch") {
        val requests = listOf(
            bashRequest,
            ConfirmationRequest("c2", "write_file", "{}", RiskLevel.DESTRUCTIVE)
        )
        val policy = TerminalConfirmationPolicy(Terminal(), ScriptedInputSource(emptyList(), confirmAnswers = listOf(ConfirmAnswer.YES)))
        runBlocking { policy.confirm(requests) } shouldBe mapOf("c1" to true, "c2" to true)
    }

    test("confirm() applies one deny-all answer to every request in a multi-call batch") {
        val requests = listOf(
            bashRequest,
            ConfirmationRequest("c2", "write_file", "{}", RiskLevel.DESTRUCTIVE)
        )
        val policy = TerminalConfirmationPolicy(Terminal(), ScriptedInputSource(emptyList(), confirmAnswers = listOf(ConfirmAnswer.NO)))
        runBlocking { policy.confirm(requests) } shouldBe mapOf("c1" to false, "c2" to false)
    }

    test("confirm() shows a tool's preview instead of raw argumentsJson when one is provided") {
        val recorder = TerminalRecorder()
        val policy = TerminalConfirmationPolicy(Terminal(terminalInterface = recorder), ScriptedInputSource(emptyList(), confirmAnswers = listOf(ConfirmAnswer.NO)))
        val request = ConfirmationRequest("c1", "write_skill", """{"id":"site-x","body":"huge blob"}""", RiskLevel.DESTRUCTIVE, preview = "Write skill 'site-x' (new skill)")

        runBlocking { policy.confirm(listOf(request)) }

        recorder.output() shouldContain "Write skill 'site-x' (new skill)"
        recorder.output() shouldNotContain "huge blob"
    }

    test("confirm() notes rule user for every call it answers, yes or no") {
        val requests = listOf(bashRequest, ConfirmationRequest("c2", "write_file", "{}", RiskLevel.DESTRUCTIVE))
        val notes = DecisionNotes()
        val policy = TerminalConfirmationPolicy(Terminal(), ScriptedInputSource(emptyList(), confirmAnswers = listOf(ConfirmAnswer.NO)))

        runBlocking { withContext(notes) { policy.confirm(requests) } }

        notes.rules shouldBe mapOf("c1" to "user", "c2" to "user")
    }

    fun rulesAt(file: java.nio.file.Path, home: java.nio.file.Path) =
        dev.sophi.core.permissions.PermissionRules.load(home.resolve("g.json"), file, home.resolve("trust.json"))

    val gitStatus = dev.sophi.core.permissions.PermissionRule("bash", "git status", dev.sophi.core.permissions.Effect.ALLOW)
    val alwaysRequest = ConfirmationRequest("c1", "bash", """{"command":"git status"}""", RiskLevel.DESTRUCTIVE, alwaysAllow = listOf(gitStatus))

    test("answering a writes the shown rule and allows the call") {
        val dir = java.nio.file.Files.createTempDirectory("rules")
        val file = dir.resolve("p.json")
        val recorder = TerminalRecorder()
        val input = ScriptedInputSource(emptyList(), confirmAnswers = listOf(ConfirmAnswer.ALWAYS))
        val rules = rulesAt(file, dir)
        val policy = TerminalConfirmationPolicy(Terminal(terminalInterface = recorder), input, rules)
        runBlocking { policy.confirm(listOf(alwaysRequest)) } shouldBe mapOf("c1" to true)
        recorder.output() shouldContain "[C] Always allow"
        recorder.output() shouldContain "git status"
        rulesAt(file, dir).active shouldBe listOf(gitStatus)
        input.offers shouldBe listOf(listOf(ConfirmAnswer.YES, ConfirmAnswer.SESSION, ConfirmAnswer.ALWAYS, ConfirmAnswer.NO))
    }

    test("a is not offered when a request has no alwaysAllow") {
        val dir = java.nio.file.Files.createTempDirectory("rules")
        val recorder = TerminalRecorder()
        val input = ScriptedInputSource(emptyList(), confirmAnswers = listOf(ConfirmAnswer.YES))
        val policy = TerminalConfirmationPolicy(Terminal(terminalInterface = recorder), input, rulesAt(dir.resolve("p.json"), dir))
        runBlocking { policy.confirm(listOf(bashRequest)) } shouldBe mapOf("c1" to true)
        recorder.output() shouldNotContain "Always allow"
        input.offers shouldBe listOf(listOf(ConfirmAnswer.YES, ConfirmAnswer.NO))
    }

    fun freshRules(dir: java.nio.file.Path) = dev.sophi.core.permissions.PermissionRules(emptyList(), emptyList(), dir.resolve("p.json"), dir.resolve("t.json"), emptySet())
    val gitOnly = dev.sophi.core.permissions.PermissionRule("bash", "git status", dev.sophi.core.permissions.Effect.ALLOW)

    test("single: options A to D, in order, when rules and alwaysAllow are set") {
        val dir = java.nio.file.Files.createTempDirectory("rules")
        val input = ScriptedInputSource(emptyList(), confirmAnswers = listOf(ConfirmAnswer.NO))
        val r = TerminalRecorder()
        runBlocking { TerminalConfirmationPolicy(Terminal(terminalInterface = r), input, freshRules(dir)).confirm(listOf(alwaysRequest)) }
        input.offers.single() shouldBe listOf(ConfirmAnswer.YES, ConfirmAnswer.SESSION, ConfirmAnswer.ALWAYS, ConfirmAnswer.NO)
        r.output() shouldContain "Press A to D · Enter or Esc denies"
        r.output() shouldContain "saves bash git status to .sophi/permissions.json"
    }
    test("single without alwaysAllow offers only Allow once and Deny") {
        val input = ScriptedInputSource(emptyList(), confirmAnswers = listOf(ConfirmAnswer.NO))
        val r = TerminalRecorder()
        runBlocking { TerminalConfirmationPolicy(Terminal(terminalInterface = r), input).confirm(listOf(bashRequest)) }
        input.offers.single() shouldBe listOf(ConfirmAnswer.YES, ConfirmAnswer.NO)
        r.output() shouldContain "Press A or B · Enter or Esc denies"
    }
    test("B adds session allows and writes nothing") {
        val dir = java.nio.file.Files.createTempDirectory("rules")
        val rules = freshRules(dir)
        val input = ScriptedInputSource(emptyList(), confirmAnswers = listOf(ConfirmAnswer.SESSION))
        runBlocking { TerminalConfirmationPolicy(Terminal(terminalInterface = TerminalRecorder()), input, rules).confirm(listOf(alwaysRequest)) } shouldBe mapOf("c1" to true)
        rules.decide("bash", listOf(dev.sophi.core.permissions.PermissionSubject("git status", true))) shouldBe dev.sophi.core.permissions.Effect.ALLOW
        java.nio.file.Files.exists(dir.resolve("p.json")) shouldBe false
    }
    val batch = listOf(
        ConfirmationRequest("c1", "bash", """{"command":"ls"}""", RiskLevel.CAUTION, alwaysAllow = listOf(gitOnly)),
        ConfirmationRequest("c2", "apply_patch", "{}", RiskLevel.CAUTION, preview = "--- a\n+++ a\n@@ a:1 @@\n-old\n+new", alwaysAllow = listOf(gitOnly)),
        ConfirmationRequest("c3", "write_file", "{}", RiskLevel.DESTRUCTIVE, alwaysAllow = listOf(gitOnly)),
    )
    test("batch has no Always and Deny is the last letter") {
        val dir = java.nio.file.Files.createTempDirectory("rules")
        val input = ScriptedInputSource(emptyList(), confirmAnswers = listOf(ConfirmAnswer.NO))
        val r = TerminalRecorder()
        runBlocking { TerminalConfirmationPolicy(Terminal(terminalInterface = r), input, freshRules(dir)).confirm(batch) }
        input.offers.single() shouldBe listOf(ConfirmAnswer.YES, ConfirmAnswer.SESSION, ConfirmAnswer.SHOW_ALL, ConfirmAnswer.NO)
        r.output() shouldContain "+1 -1"
        r.output() shouldContain "[D] Deny"
    }
    test("Show every diff prints each preview in full and asks again") {
        val dir = java.nio.file.Files.createTempDirectory("rules")
        val input = ScriptedInputSource(emptyList(), confirmAnswers = listOf(ConfirmAnswer.SHOW_ALL, ConfirmAnswer.NO))
        val r = TerminalRecorder()
        val two = batch.take(2).map { it.copy(preview = if (it.callId == "c1") "+first" else it.preview) }
        runBlocking { TerminalConfirmationPolicy(Terminal(terminalInterface = r), input, freshRules(dir)).confirm(two) } shouldBe mapOf("c1" to false, "c2" to false)
        input.offers.size shouldBe 2
        r.output() shouldContain "+first"
        r.output() shouldContain "+new"
    }

    test("a failed rule write warns and still allows the call") {
        val dir = java.nio.file.Files.createTempDirectory("rules")
        val file = dir.resolve("p.json")
        val rules = rulesAt(file, dir)
        java.nio.file.Files.writeString(file, "{ not json")
        val recorder = TerminalRecorder()
        val input = ScriptedInputSource(emptyList(), confirmAnswers = listOf(ConfirmAnswer.ALWAYS))
        val policy = TerminalConfirmationPolicy(Terminal(terminalInterface = recorder), input, rules)
        runBlocking { policy.confirm(listOf(alwaysRequest)) } shouldBe mapOf("c1" to true)
        recorder.output() shouldContain "Could not save the rule:"
    }

    fun shown(vararg requests: ConfirmationRequest, answers: List<ConfirmAnswer> = listOf(ConfirmAnswer.NO), rules: dev.sophi.core.permissions.PermissionRules? = null): String {
        val r = TerminalRecorder(width = 200) // wide, so a long rule list is shown whole
        runBlocking { TerminalConfirmationPolicy(Terminal(terminalInterface = r), ScriptedInputSource(emptyList(), confirmAnswers = answers), rules).confirm(requests.toList()) }
        return r.output()
    }
    test("a call that only reaches the network is tagged NETWORK, not DESTRUCTIVE") {
        val fetch = ConfirmationRequest("c1", "fetch_url", """{"url":"https://example.com"}""", RiskLevel.DESTRUCTIVE,
            effects = setOf(dev.sophi.core.tools.EffectKind.NETWORK))
        shown(fetch) shouldContain "NETWORK"
        shown(fetch) shouldNotContain "DESTRUCTIVE"
        shown(fetch.copy(effects = dev.sophi.core.tools.EffectKind.entries.toSet())) shouldContain "DESTRUCTIVE"
    }
    test("a multi-line command shows every line as its own row, not collapsed") {
        val out = shown(ConfirmationRequest("c1", "bash", """{"command":"echo done\nrm -rf ~/src"}""", RiskLevel.DESTRUCTIVE))
        out shouldContain "┃ echo done"
        out shouldContain "┃ rm -rf ~/src"
        out shouldNotContain "echo done rm"
    }
    test("invoke_claude_code shows both the project and the task") {
        val out = shown(ConfirmationRequest("c1", "invoke_claude_code", """{"project_path":"~/code/acme-api","task":"fix the flaky test"}""", RiskLevel.DESTRUCTIVE))
        out shouldContain "project_path: ~/code/acme-api"
        out shouldContain "task: fix the flaky test"
    }
    test("write_file shows its content, and a long value is cut with its length") {
        val out = shown(ConfirmationRequest("c1", "write_file", """{"path":"a.txt","content":"${"x".repeat(500)}"}""", RiskLevel.DESTRUCTIVE))
        out shouldContain "path: a.txt"
        out shouldContain "content: " + "x".repeat(400) + "… (500 chars)"
    }
    test("control sequences in an argument never reach the terminal") {
        val out = shown(ConfirmationRequest("c1", "bash", "{\"command\":\"ls\\u001b[2J\"}", RiskLevel.DESTRUCTIVE))
        out shouldNotContain "\u001b[2J"
    }
    test("Show every diff prints every argument of a call without a preview") {
        val two = listOf(
            ConfirmationRequest("c1", "bash", """{"command":"ls"}""", RiskLevel.CAUTION),
            ConfirmationRequest("c2", "write_file", """{"path":"a.txt","content":"hello-body"}""", RiskLevel.DESTRUCTIVE),
            ConfirmationRequest("c3", "apply_patch", "{}", RiskLevel.CAUTION, preview = "+new"),
        )
        val out = shown(*two.toTypedArray(), answers = listOf(ConfirmAnswer.SHOW_ALL, ConfirmAnswer.NO))
        out shouldContain "content: hello-body"
    }
    test("the session option says what it allows until sophi exits, with any call for a null pattern") {
        val dir = java.nio.file.Files.createTempDirectory("rules")
        val any = dev.sophi.core.permissions.PermissionRule("okta.deactivate_user", null, dev.sophi.core.permissions.Effect.ALLOW)
        shown(alwaysRequest, rules = freshRules(dir)) shouldContain "allows bash git status until sophi exits"
        shown(alwaysRequest.copy(alwaysAllow = listOf(any)), rules = freshRules(dir)) shouldContain "allows okta.deactivate_user (any call) until sophi exits"
        shown(alwaysRequest, alwaysRequest.copy(callId = "c2", alwaysAllow = listOf(any)), rules = freshRules(dir)) shouldContain "allows bash git status, okta.deactivate_user (any call) until sophi exits"
    }
    test("batch rows align the argument column to the longest tool name") {
        val out = shown(
            ConfirmationRequest("c1", "bash", """{"command":"ls"}""", RiskLevel.CAUTION),
            ConfirmationRequest("c2", "apply_patch", """{"path":"a.kt"}""", RiskLevel.CAUTION),
            ConfirmationRequest("c3", "write_file", """{"path":"b.kt"}""", RiskLevel.DESTRUCTIVE),
        )
        out shouldContain "┃ bash         ls"
        out shouldContain "┃ apply_patch  a.kt"
        out shouldContain "┃ write_file   b.kt"
    }
    test("batch B adds the session allows of every request and writes nothing") {
        val dir = java.nio.file.Files.createTempDirectory("rules")
        val rules = freshRules(dir)
        val ls = dev.sophi.core.permissions.PermissionRule("bash", "ls", dev.sophi.core.permissions.Effect.ALLOW)
        val a = dev.sophi.core.permissions.PermissionRule("write_file", "a.txt", dev.sophi.core.permissions.Effect.ALLOW)
        val two = listOf(
            ConfirmationRequest("c1", "bash", """{"command":"ls"}""", RiskLevel.CAUTION, alwaysAllow = listOf(ls)),
            ConfirmationRequest("c2", "write_file", """{"path":"a.txt"}""", RiskLevel.DESTRUCTIVE, alwaysAllow = listOf(a)),
        )
        val input = ScriptedInputSource(emptyList(), confirmAnswers = listOf(ConfirmAnswer.SESSION))
        runBlocking { TerminalConfirmationPolicy(Terminal(terminalInterface = TerminalRecorder()), input, rules).confirm(two) } shouldBe mapOf("c1" to true, "c2" to true)
        rules.active shouldBe listOf(ls, a)
        java.nio.file.Files.exists(dir.resolve("p.json")) shouldBe false
        java.nio.file.Files.exists(dir.resolve("t.json")) shouldBe false
    }
    test("a batch preview without a hunk header shows its first 12 lines") {
        val preview = (1..15).joinToString("\n") { "+line$it" }
        val out = shown(
            ConfirmationRequest("c1", "write_file", """{"path":"a.txt"}""", RiskLevel.CAUTION, preview = preview),
            ConfirmationRequest("c2", "bash", """{"command":"ls"}""", RiskLevel.CAUTION),
        )
        out shouldContain "+line12"
        out shouldNotContain "+line13"
    }
    test("a cancelled prompt puts the bar back to Running, and so does a cancelled loop-guard question") {
        val bar = RecordingStatusBar()
        val cancelling = object : InputSource by ScriptedInputSource(emptyList()) {
            override suspend fun awaitConfirmation(options: List<ConfirmAnswer>): ConfirmAnswer = throw kotlinx.coroutines.CancellationException("remote answered")
        }
        runCatching { runBlocking { TerminalConfirmationPolicy(Terminal(terminalInterface = TerminalRecorder()), cancelling, statusBar = bar).confirm(listOf(bashRequest)) } }
        bar.activities shouldBe listOf(Activity.NeedsYou("permission"), Activity.Running(null))
        bar.activities.clear()
        runCatching { runBlocking { TerminalLoopGuardPolicy(Terminal(terminalInterface = TerminalRecorder()), cancelling, bar).askToContinue("same call") } }
        bar.activities shouldBe listOf(Activity.NeedsYou("stuck"), Activity.Running(null))
    }
    test("the bar says Needs you before the answer and Running after; a batch counts its actions") {
        val bar = RecordingStatusBar()
        val one = TerminalConfirmationPolicy(Terminal(terminalInterface = TerminalRecorder()), ScriptedInputSource(emptyList(), confirmAnswers = listOf(ConfirmAnswer.NO)), statusBar = bar)
        runBlocking { one.confirm(listOf(bashRequest)) }
        bar.activities shouldBe listOf(Activity.NeedsYou("permission"), Activity.Running(null))
        bar.activities.clear()
        val three = (1..3).map { ConfirmationRequest("c$it", "bash", """{"command":"ls"}""", RiskLevel.CAUTION) }
        val many = TerminalConfirmationPolicy(Terminal(terminalInterface = TerminalRecorder()), ScriptedInputSource(emptyList(), confirmAnswers = listOf(ConfirmAnswer.NO)), statusBar = bar)
        runBlocking { many.confirm(three) }
        bar.activities shouldBe listOf(Activity.NeedsYou("3 actions"), Activity.Running(null))
    }
})
