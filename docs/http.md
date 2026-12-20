# SoPhi over HTTP (sophi-web)

[← Back to the README](../README.md)


Run SoPhi as a Spring Boot service so a frontend, another service, or a
mobile app can talk to it over REST/SSE.

```bash
mvn -pl sophi-web -am spring-boot:run
```

Endpoints (`AgentController`, base path `/api`):

```
POST /api/sessions?title=...          create a session -> {id, entryCount, lastModified}
GET  /api/sessions                    list sessions
POST /api/sessions/{id}/turn          { "input": "..." } -> { sessionId, reply }
GET  /api/sessions/{id}/stream?input=...   Server-Sent Events, one event per token
POST /api/sessions/{id}/feedback      { "polarity": "positive|negative", "reason"?, "entryIndex"? } -> rate a reply
```

Example:

```bash
curl -X POST localhost:8080/api/sessions
curl -X POST localhost:8080/api/sessions/<id>/turn \
  -H 'Content-Type: application/json' -d '{"input": "hello"}'
curl -N "localhost:8080/api/sessions/<id>/stream?input=hello"   # SSE stream
```

**Good for:** powering a chat UI, a Slack/Discord bot, or any client that
needs the agent behind a network boundary rather than in-process.


## OpenAI-compatible API

Open WebUI, Raycast, editors and the OpenAI SDKs can talk to SoPhi through `/v1/models` and
`/v1/chat/completions` (plain JSON, or `"stream": true` for OpenAI's `chat.completion.chunk` events ending in
`data: [DONE]`). Two ways to run it:

```bash
sophi serve --openai              # from the CLI, with your settings; --port (default 8484), --host
mvn -pl sophi-web -am spring-boot:run   # sophi-web serves the same routes on its port (8080)
```

Both listen on `127.0.0.1` only unless you say otherwise (`--host`, or `server.address` in sophi-web), and both
need a local token: it is made on first start in `~/.sophi/openai-token` (sophi-web: `sophi.openai.token-file`).
Give it to the client as its API key; `sophi serve --openai` prints the base URL and where the token is.

```bash
curl http://127.0.0.1:8484/v1/chat/completions \
  -H "Authorization: Bearer $(cat ~/.sophi/openai-token)" -H 'Content-Type: application/json' \
  -d '{"model":"sophi","messages":[{"role":"user","content":"What is in this folder?"}]}'
```

- **model** picks the agent: `sophi` is SoPhi itself; every agent definition in `~/.sophi/agents` is a model under
  its `name` (its prompt, only its tools, its rules on top of yours). `/v1/models` lists them.
- **Tools run on SoPhi's side**, under your permission rules and audit log; tools a client sends are ignored.
  Nobody can approve a call over the API, so a call that needs a yes is refused with a note to the model, and the
  third refusal ends the turn with the blocked calls listed, as scheduled runs do.
- **Conversations:** each request starts a fresh session; the earlier messages go along as a transcript. To continue
  a SoPhi session, send its id in the `X-SoPhi-Session` header (or the `user` field); then only the last message is
  sent. Every reply carries `X-SoPhi-Session`.
- Not yet: image parts, `usage` token counts, tool calls returned to the client.
