# Embedding SoPhi in your JVM app (sophi-sdk)

[← Back to the README](../README.md)


Use the `RuntimeBuilder` DSL to wire up a runtime with your own tools and
plugins, no CLI or HTTP layer required.

```kotlin
import dev.sophi.sdk.Sophi
import dev.sophi.ai.providers.buildOpenAiCompatProvider
import java.nio.file.Path

val runtime = Sophi.runtime {
    // any LLMProvider; here a local OpenAI-compatible server (LM Studio on :1234, llama.cpp on :8080)
    provider = buildOpenAiCompatProvider(baseUrl = "http://localhost:1234/v1", apiKey = null, model = "qwen3-8b")
    model = "qwen3-8b"
    systemPrompt = "You are a build assistant."
    contextWindowTokens(32_768)              // required: your model's context window, in tokens

    builtinTools(root = Path.of("").toAbsolutePath()) // read_file, grep, bash, ...
    tool(MyCustomTool())                     // implement dev.sophi.core.tools.Tool
    grants(setOf("bash"))                    // tool names this runtime may use without confirmation
}

val sessionId = runtime.newSession(title = "release-check")
val reply = runtime.turn(sessionId, "What changed since the last tag?")
```

`provider` accepts any `LLMProvider`. Ollama is `http://localhost:11434/v1` and vLLM typically `:8000/v1`.
For Claude, use `dev.sophi.ai.providers.buildClaudeProvider` (from `sophi-ai`) with the model you choose:

```kotlin
import dev.sophi.ai.providers.buildClaudeProvider

val runtime = Sophi.runtime {
    val claudeModel = "<the Claude model id you chose>"   // required: SoPhi has no default model
    provider = buildClaudeProvider(apiKey = checkNotNull(System.getenv("ANTHROPIC_API_KEY")), model = claudeModel)
    model = claudeModel
    systemPrompt = "You are a build assistant."
    contextWindowTokens(200_000)
}
```

A custom tool is just:

```kotlin
class MyCustomTool : dev.sophi.core.tools.Tool {
    override val name = "my_tool"
    override val description = "Does something useful"
    override val parametersJson = """{"type":"object","properties":{}}"""
    override suspend fun execute(argumentsJson: String): String = "result"
}
```

**Good for:** bolting an agent onto an existing JVM app (CI tool, internal
dashboard, batch job) without standing up a separate service.


## From Java

`dev.sophi.sdk.SophiJava` wraps the runtime in `CompletableFuture`s: `newSession`,
`turn`, and `turn` with a `Consumer<TurnEvent>` for streaming. Cancelling a turn's
future stops the turn; a turn already under way is saved as stopped by the user.
`close()` waits up to 5 seconds for running turns to save themselves before closing the runtime.

```java
import dev.sophi.ai.providers.ProviderFactoryKt;
import dev.sophi.sdk.SophiJava;
import java.time.Duration;

try (SophiJava sophi = SophiJava.build(b -> {
    b.setProvider(ProviderFactoryKt.buildOpenAiCompatProvider(
        "http://localhost:11434/v1",           // Ollama; vLLM is typically :8000/v1
        null,                                  // no-auth mode for local servers
        "qwen2.5:7b",
        "openai-compat", Duration.ofSeconds(60), 2, null));
    b.setModel("qwen2.5:7b");
    b.contextWindowTokens(32_768);
    b.setSystemPrompt("You are a build assistant.");
})) {
    String id = sophi.newSession("release-check").get();
    String reply = sophi.turn(id, "What changed since the last tag?").get();
}
```

Anything else on `SophiRuntime` is reachable through `sophi.getRuntime()`; its
`suspend` functions are not callable from Java.

## Reports

`reports(dir, dayEvents, scheduleDir)` on the builder (experimental) turns reports on. It registers `save_report` and `my_day`, lets `session_search` find saved reports and `read_file` read `dir` (default `~/.sophi/reports`), and lets scheduled tasks with `saveReport` leave one. The store is `runtime.reportStore`.

`my_day` lists what is still ahead today. A host with a calendar passes `dayEvents`, a function `(fromMs, toMs) -> List<DayEvent>` that reads it; without one the calendar section is empty. A host that wants the view outside the model's tool loop can call `myDay(...)` itself with its own events. RPC prompts that start with `/research` run as the research recipe.

## Stability

The stable API is `Sophi`, `SophiRuntime`, `RuntimeBuilder`, `SophiJava`, `ModelInfo`,
`FallbackModel` and `PlanFirstSettings`, except members marked with an annotation below. It follows semantic
versioning from the first Maven Central release. Types these expose from other SoPhi modules
(`sophi-core`, `sophi-memory`, `sophi-schedule` and the rest) aren't covered by that promise yet. CI fails a build that breaks binary compatibility of the stable types against the last release.

APIs marked `@ExperimentalSophiApi` work, but may change in a minor release. Opt in with
`@OptIn(ExperimentalSophiApi::class)` to use them.

APIs marked `@InternalSophiApi` are SoPhi's own host glue (the CLI uses them). They carry no
compatibility promise; don't build on them.

Java callers see no opt-in check: the annotations still mark which promise applies.
