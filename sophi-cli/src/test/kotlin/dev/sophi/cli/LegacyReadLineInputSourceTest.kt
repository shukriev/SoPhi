package dev.sophi.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking

class LegacyReadLineInputSourceTest : FunSpec({
    fun confirm(line: String, options: List<ConfirmAnswer>): ConfirmAnswer {
        val saved = System.`in`
        System.setIn(line.byteInputStream())
        try { return runBlocking { LegacyReadLineInputSource().awaitConfirmation(options) } } finally { System.setIn(saved) }
    }

    test("y answers YES when YES is offered, and a letter picks by position") {
        confirm("y\n", listOf(ConfirmAnswer.YES, ConfirmAnswer.NO)) shouldBe ConfirmAnswer.YES
        confirm("b\n", listOf(ConfirmAnswer.YES, ConfirmAnswer.SESSION, ConfirmAnswer.NO)) shouldBe ConfirmAnswer.SESSION
    }

    test("y is not an alias for YES when YES is not offered") {
        confirm("y\n", listOf(ConfirmAnswer.SESSION, ConfirmAnswer.NO)) shouldBe ConfirmAnswer.NO
    }
})
