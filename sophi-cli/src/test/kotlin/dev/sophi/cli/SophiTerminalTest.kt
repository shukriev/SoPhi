package dev.sophi.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.async
import org.jline.terminal.Terminal
import org.jline.terminal.impl.DumbTerminal
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class SophiTerminalTest : FunSpec({
    // Built directly via the DumbTerminal(InputStream, OutputStream) constructor rather than
    // TerminalBuilder: with custom (non-system) streams, TerminalBuilder's provider negotiation
    // (ffm/jni/exec) ignores the `.dumb(true)` hint and picks a provider based on env ($TERM etc),
    // which is both non-deterministic and not actually a dumb terminal. DumbTerminal's own
    // constructor always yields a genuine Terminal.TYPE_DUMB terminal wired to the given streams.
    fun terminalWithInput(input: String): Terminal =
        DumbTerminal(ByteArrayInputStream(input.toByteArray()), ByteArrayOutputStream())

    /** A clock that returns [times] in order, then repeats the last one. */
    fun clock(vararg times: Long): () -> Long { var i = 0; return { times[minOf(i++, times.lastIndex)] } }
    // Each key arrives well after the confirmation appeared, so none falls in the grace window.
    fun pastGrace(): () -> Long { var t = 0L; return { t.also { t += CONFIRMATION_GRACE_MS } } }

    test("readLine() returns a single submitted line") {
        val sophi = SophiTerminal(terminalWithInput("hello\n"))
        sophi.readLine("> ") shouldBe "hello"
    }

    test("readLine() joins a backslash-continued line with a real newline, stripping the backslash") {
        val sophi = SophiTerminal(terminalWithInput("first\\\nsecond\n"))
        sophi.readLine("> ") shouldBe "first\nsecond"
    }

    test("readLine() returns null at end of input") {
        val sophi = SophiTerminal(terminalWithInput(""))
        sophi.readLine("> ") shouldBe null
    }

    test("isInteractive is false for a dumb terminal") {
        val sophi = SophiTerminal(terminalWithInput("anything\n"))
        sophi.isInteractive shouldBe false
    }

    // A confirmation prompt must never open its own, independent read of the terminal: that would
    // race the awaitControlKeys loop (already active for the whole turn) for the same keystrokes
    // and could starve one of them forever. Instead it registers interest via awaitYesNo() and the
    // one active reader loop resolves it — proven here by feeding a single 'y' byte and asserting
    // the SAME awaitControlKeys() call (not a second reader) is what delivers the answer.
    test("awaitYesNo() is resolved by the concurrently-running awaitControlKeys loop reading 'y'") {
        val sophi = SophiTerminal(terminalWithInput("y"), now = pastGrace())
        val controlKeysJob = async { sophi.awaitControlKeys('T', onToggle = {}) }
        val answer = sophi.awaitYesNo()
        answer shouldBe true
        controlKeysJob.cancel()
    }

    test("awaitYesNo() resolves false when the awaitControlKeys loop reads 'n'") {
        val sophi = SophiTerminal(terminalWithInput("n"), now = pastGrace())
        val controlKeysJob = async { sophi.awaitControlKeys('T', onToggle = {}) }
        val answer = sophi.awaitYesNo()
        answer shouldBe false
        controlKeysJob.cancel()
    }

    test("awaitYesNo() does not consume a byte that doesn't answer it, and doesn't trigger the toggle") {
        var toggled = false
        val sophi = SophiTerminal(terminalWithInput("qy"), now = pastGrace())
        val controlKeysJob = async { sophi.awaitControlKeys('T', onToggle = { toggled = true }) }
        val answer = sophi.awaitYesNo()
        answer shouldBe true
        toggled shouldBe false
        controlKeysJob.cancel()
    }

    val yac = listOf(ConfirmAnswer.YES, ConfirmAnswer.ALWAYS, ConfirmAnswer.NO)
    val four = listOf(ConfirmAnswer.YES, ConfirmAnswer.SESSION, ConfirmAnswer.ALWAYS, ConfirmAnswer.NO)
    // Runs both reader branches: raw (no onKey) and decoded (onKey set).
    suspend fun confirmWith(keys: String, options: List<ConfirmAnswer>, onKey: (suspend (TurnKey) -> Unit)? = null): ConfirmAnswer =
        kotlinx.coroutines.coroutineScope {
            val sophi = SophiTerminal(terminalWithInput(keys), now = pastGrace())
            val job = async { sophi.awaitControlKeys('T', onToggle = {}, onKey = onKey) }
            sophi.awaitConfirmation(options).also { job.cancel() }
        }

    val noop: suspend (TurnKey) -> Unit = {}
    for ((branch, onKey) in listOf("raw" to null, "decoded" to noop)) {
        test("[$branch] letters map by position: c is the third option") { confirmWith("c", four, onKey) shouldBe ConfirmAnswer.ALWAYS }
        test("[$branch] y and n are aliases; the old a now means Allow once") {
            confirmWith("y", four, onKey) shouldBe ConfirmAnswer.YES
            confirmWith("A", four, onKey) shouldBe ConfirmAnswer.YES
            confirmWith("n", four, onKey) shouldBe ConfirmAnswer.NO
        }
        test("[$branch] awaitYesNo ignores a and b, then accepts y; Enter denies") {
            suspend fun yn(keys: String) = kotlinx.coroutines.coroutineScope {
                val sophi = SophiTerminal(terminalWithInput(keys), now = pastGrace())
                val job = async { sophi.awaitControlKeys('T', onToggle = {}, onKey = onKey) }
                sophi.awaitYesNo().also { job.cancel() }
            }
            yn("ay") shouldBe true
            yn("bn") shouldBe false
            yn("a\r") shouldBe false
        }
        test("[$branch] the loop guard still takes A as Keep going") {
            val sophi = SophiTerminal(terminalWithInput("a"), now = pastGrace())
            kotlinx.coroutines.coroutineScope {
                val job = async { sophi.awaitControlKeys('T', onToggle = {}, onKey = onKey) }
                TerminalLoopGuardPolicy(com.github.ajalt.mordant.terminal.Terminal(terminalInterface = com.github.ajalt.mordant.terminal.TerminalRecorder()), JLineInputSource(sophi)).askToContinue("x") shouldBe true
                job.cancel()
            }
        }
        test("[$branch] y and n are ignored when YES or NO is not offered") {
            confirmWith("yb", listOf(ConfirmAnswer.SESSION, ConfirmAnswer.ALWAYS), onKey) shouldBe ConfirmAnswer.ALWAYS
            confirmWith("nb", listOf(ConfirmAnswer.YES, ConfirmAnswer.SESSION), onKey) shouldBe ConfirmAnswer.SESSION
        }
        test("[$branch] Enter and Esc deny") {
            confirmWith("\r", four, onKey) shouldBe ConfirmAnswer.NO
            confirmWith("\u001b", four, onKey) shouldBe ConfirmAnswer.NO
        }
        test("[$branch] a key outside the offered options is ignored and the prompt stays open") {
            confirmWith("dx7Zb", listOf(ConfirmAnswer.YES, ConfirmAnswer.SESSION, ConfirmAnswer.NO), onKey) shouldBe ConfirmAnswer.SESSION
        }
    }

    // Nobody was typing when the prompt appeared, so there is no steer to protect: the first key answers it at once.
    test("a key pressed right as a confirmation appears answers it when nobody was typing") {
        for (onKey in listOf<(suspend (TurnKey) -> Unit)?>(null, {})) {
            val sophi = SophiTerminal(terminalWithInput("b"), now = clock(0, 10))
            val controlKeysJob = async { sophi.awaitControlKeys('T', onToggle = {}, onKey = onKey) }
            kotlinx.coroutines.withTimeout(3000) { sophi.awaitConfirmation(yac) } shouldBe ConfirmAnswer.ALWAYS
            controlKeysJob.cancel()
        }
    }

    // Typing a steer when a confirmation pops up must not answer it: 'a' would write an allow rule, 'y' approve a
    // destructive call. A key within the grace window before the prompt means someone is typing; then keys within the
    // window are dropped, and each dropped key restarts the wait.
    test("while someone is typing, keys keep the confirmation closed until they stop") {
        val typed = kotlinx.coroutines.CompletableDeferred<Unit>()
        val registered = kotlinx.coroutines.CompletableDeferred<Unit>()
        // x (typing, t=0) · prompt (t=100) · b (300, dropped) · b (600, dropped) · y (1100, answers)
        val sophi = SophiTerminal(terminalWithInput("xbby"), now = clock(0, 100, 300, 600, 600 + CONFIRMATION_GRACE_MS))
        val controlKeysJob = async {
            sophi.awaitControlKeys('T', onToggle = {}, onKey = { if (it == TurnKey.Text('x')) { typed.complete(Unit); registered.await() } })
        }
        typed.await()
        val answer = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { sophi.awaitConfirmation(yac) }
        registered.complete(Unit)
        kotlinx.coroutines.withTimeout(3000) { answer.await() } shouldBe ConfirmAnswer.YES
        controlKeysJob.cancel()
    }

    // A paste arriving while a confirmation is up must not answer it: its markers start with ESC
    // (which would mean "no") and the pasted text may hold an answer key.
    test("a paste during a confirmation doesn't answer it") {
        val sophi = SophiTerminal(terminalWithInput("\u001b[200~n b\u001b[201~y"), now = pastGrace())
        val controlKeysJob = async { sophi.awaitControlKeys('T', onToggle = {}, onKey = {}) }
        sophi.awaitConfirmation(yac) shouldBe ConfirmAnswer.YES
        controlKeysJob.cancel()
    }

    // printAbove routes through JLine's own out-of-band message API rather than a raw println,
    // so a message arriving asynchronously (a fire-and-forget background job's warning, say)
    // doesn't get glued onto whatever the active readLine() prompt already rendered.
    test("printAbove() writes the given text to the terminal") {
        val output = ByteArrayOutputStream()
        val sophi = SophiTerminal(DumbTerminal(ByteArrayInputStream(ByteArray(0)), output))

        sophi.printAbove("memory: encoder returned output that didn't match the expected schema")

        output.toString() shouldContain "memory: encoder returned output that didn't match the expected schema"
    }

    test("Ctrl+O prints the last thinking above the prompt") {
        val out = ByteArrayOutputStream()
        val sophi = SophiTerminal(DumbTerminal(ByteArrayInputStream("\u000Fhi\n".toByteArray()), out))
        sophi.thinking = { "because" }
        sophi.readLine("> ") shouldBe "hi"
        out.toString() shouldContain "because"
    }
})
