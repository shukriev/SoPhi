package dev.sophi.ai.api

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.collect

class UnavailableProviderTest : FunSpec({
    test("every call throws ModelUnavailableException with the reason") {
        val p = UnavailableProvider("nothing answers on 127.0.0.1:1234")
        p.name shouldBe "unavailable"
        val req = CompletionRequest(messages = listOf(Message(MessageRole.USER, "hi")), model = "m")
        shouldThrow<ModelUnavailableException> { p.complete(req) }.message shouldBe "nothing answers on 127.0.0.1:1234"
        shouldThrow<ModelUnavailableException> { p.stream(req).collect() }.message shouldBe "nothing answers on 127.0.0.1:1234"
    }
})
