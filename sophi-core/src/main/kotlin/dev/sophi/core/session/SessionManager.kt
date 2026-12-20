package dev.sophi.core.session

interface SessionManager {
    fun create(title: String? = null, parentSessionId: String? = null): AgentSession
    fun save(session: AgentSession)
    fun load(sessionId: String): AgentSession
    fun list(): List<SessionMeta>
    fun saveConfigSnapshot(sessionId: String, model: String, systemPrompt: String?) {}
    fun rename(sessionId: String, title: String) {}
    fun delete(sessionId: String) {}
    /** Writes the running turn's [TurnMarker] for [sessionId], or deletes it when null. See [trackTurn]. */
    fun markTurn(sessionId: String, marker: TurnMarker?) {}
    /** Every turn marker on disk, by session id: running turns and interrupted ones. See [interruptedTurns]. */
    fun turnMarkers(): Map<String, TurnMarker> = emptyMap()
}
