package dev.sophi.sdk;

import dev.sophi.ai.providers.ProviderFactoryKt;
import dev.sophi.core.session.SessionEntry;
import dev.sophi.sdk.SophiJava;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SophiJavaTest {
    @TempDir Path dir;

    private SophiJava sophi(dev.sophi.ai.api.LLMProvider provider) {
        return SophiJava.build(b -> {
            b.setProvider(provider);
            b.setModel("m");
            b.setSessionsDir(dir);
            b.setUsageLogPath(null);
            b.contextWindowTokens(100_000);
        });
    }

    @Test
    void turnReturnsTheReply() throws Exception {
        try (SophiJava sophi = sophi(JavaFakes.replying("hi"))) {
            String id = sophi.newSession("java").get(10, SECONDS);
            assertEquals("hi", sophi.turn(id, "hello").get(10, SECONDS));
            StringBuilder streamed = new StringBuilder();
            sophi.turn(id, "again", e -> streamed.append(e.getClass().getSimpleName()).append(' ')).get(10, SECONDS);
            assertTrue(streamed.toString().contains("Token"), streamed.toString());
        }
    }

    @Test
    void cancellingTheFutureStopsTheTurnAndSavesItAsStopped() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        try (SophiJava sophi = sophi(JavaFakes.hanging(started))) {
            String id = sophi.newSession(null).get(10, SECONDS);
            CompletableFuture<String> turn = sophi.turn(id, "hello");
            assertTrue(started.await(5, SECONDS));
            turn.cancel(true);
            long deadline = System.nanoTime() + SECONDS.toNanos(5);
            String reason = null;
            while (System.nanoTime() < deadline) {
                List<SessionEntry> branch = sophi.getRuntime().getSessionManager().load(id).branch();
                reason = branch.isEmpty() ? null : branch.get(branch.size() - 1).getMetadata().get("stopReason");
                if ("UserStopped".equals(reason)) break;
                Thread.sleep(20);
            }
            assertEquals("UserStopped", reason);
        }
    }

    @Test
    void closeWaitsForARunningTurnToSaveItselfAsStopped() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        SophiJava sophi = sophi(JavaFakes.hanging(started));
        String id = sophi.newSession(null).get(10, SECONDS);
        sophi.turn(id, "hello");
        assertTrue(started.await(5, SECONDS));
        sophi.close();
        List<SessionEntry> branch = sophi.getRuntime().getSessionManager().load(id).branch();
        assertEquals("UserStopped", branch.get(branch.size() - 1).getMetadata().get("stopReason"));
    }

    /** docs/sdk.md "From Java", verbatim; extra lines: a temp sessions dir, no usage log, a fake provider set after the real one. */
    @Test
    void docsJavaExampleCompilesAndRuns() throws Exception {
try (SophiJava sophi = SophiJava.build(b -> {
    b.setProvider(ProviderFactoryKt.buildOpenAiCompatProvider(
        "http://localhost:11434/v1",           // Ollama; vLLM is typically :8000/v1
        null,                                  // no-auth mode for local servers
        "qwen2.5:7b",
        "openai-compat", Duration.ofSeconds(60), 2, null));
    b.setProvider(JavaFakes.replying("ok"));
    b.setSessionsDir(dir);
    b.setUsageLogPath(null);
    b.setModel("qwen2.5:7b");
    b.contextWindowTokens(32_768);
    b.setSystemPrompt("You are a build assistant.");
})) {
    String id = sophi.newSession("release-check").get();
    String reply = sophi.turn(id, "What changed since the last tag?").get();
    assertEquals("ok", reply);
}
    }
}
