package dev.sophi.core

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.string.shouldStartWith

class TestHomeTest : FunSpec({
    test("tests get a home of their own, so a default path like ~/.sophi/audit.jsonl never lands in the user's home") {
        System.getProperty("user.home") shouldStartWith System.getProperty("user.dir")
    }
})
