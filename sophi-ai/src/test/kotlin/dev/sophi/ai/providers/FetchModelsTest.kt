package dev.sophi.ai.providers

import com.sun.net.httpserver.HttpServer
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.net.InetSocketAddress

class FetchModelsTest : FunSpec({
    val auth = mutableListOf<String?>()
    fun server(status: Int, body: String): Pair<HttpServer, String> {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/v1/models") { ex ->
            auth += ex.requestHeaders.getFirst("Authorization")
            val bytes = body.toByteArray()
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        s.start()
        return s to "http://127.0.0.1:${s.address.port}/v1"
    }
    beforeTest { auth.clear() }

    test("200 lists chat models only, with the bearer token") {
        val (s, url) = server(200, """{"data":[{"id":"a"},{"id":"nomic-embed"}]}""")
        try {
            fetchModels(url, "tok-1") shouldBe ModelList.Models(listOf("a"))
            auth shouldBe listOf("Bearer tok-1")
        } finally { s.stop(0) }
    }

    test("no token, no Authorization header") {
        val (s, url) = server(200, """{"data":[]}""")
        try {
            fetchModels(url, null) shouldBe ModelList.Models(emptyList())
            auth shouldBe listOf(null)
        } finally { s.stop(0) }
    }

    test("401 and 403 are Refused") {
        for (code in listOf(401, 403)) {
            val (s, url) = server(code, "no")
            try { fetchModels(url, "bad") shouldBe ModelList.Refused } finally { s.stop(0) }
        }
    }

    test("a closed port or a non-models answer is Unreachable") {
        val port = java.net.ServerSocket(0).use { it.localPort }
        fetchModels("http://127.0.0.1:$port/v1", null).shouldBeInstanceOf<ModelList.Unreachable>()
        val (s, url) = server(500, "oops")
        try { fetchModels(url, null).shouldBeInstanceOf<ModelList.Unreachable>() } finally { s.stop(0) }
    }
})
