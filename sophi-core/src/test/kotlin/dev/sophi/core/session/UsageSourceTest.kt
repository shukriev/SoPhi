package dev.sophi.core.session

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

class UsageSourceTest : FunSpec({
    test("absent is chat; the innermost source wins") {
        UsageSource.of(currentCoroutineContext()) shouldBe "chat"
        withContext(UsageSource.SCHEDULE) {
            UsageSource.of(currentCoroutineContext()) shouldBe "schedule"
            withContext(UsageSource.SUBAGENT) { UsageSource.of(currentCoroutineContext()) shouldBe "subagent" }
        }
    }
})
