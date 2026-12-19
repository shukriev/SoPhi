package dev.sophi.schedule.model

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class CheckModelTest : FunSpec({
    test("parse reads every operator with or without spaces") {
        Threshold.parse("> 90") shouldBe Threshold(">", 90.0)
        Threshold.parse(">=5") shouldBe Threshold(">=", 5.0)
        Threshold.parse("!= 0") shouldBe Threshold("!=", 0.0)
        Threshold.parse("<= 1.5") shouldBe Threshold("<=", 1.5)
        Threshold.parse("== 3") shouldBe Threshold("==", 3.0)
        Threshold.parse("< 10") shouldBe Threshold("<", 10.0)
    }

    test("parse refuses what isn't a threshold") {
        listOf("above 90", "> ", "=> 3", "").forEach { Threshold.parse(it) shouldBe null }
    }

    test("parse rejects non-numbers and non-finite numbers") {
        listOf("> abc", ".5", "90%", "above 90", "", "> " + "9".repeat(400)).forEach { Threshold.parse(it) shouldBe null }
    }

    test("breached applies the operator") {
        Threshold(">", 90.0).breached(95.0) shouldBe true
        Threshold(">", 90.0).breached(90.0) shouldBe false
        Threshold(">=", 90.0).breached(90.0) shouldBe true
        Threshold("!=", 0.0).breached(0.0) shouldBe false
        Threshold("~", 0.0).breached(1.0) shouldBe false
    }
})
