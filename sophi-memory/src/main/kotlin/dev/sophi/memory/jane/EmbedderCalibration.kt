package dev.sophi.memory.jane

/**
 * Similarity thresholds and query instruction for a memory embedder whose scores sit on another scale than
 * nomic-embed-text, the model [JanesPalaceConfig]'s defaults were tuned on. multilingual-e5-large-instruct packs
 * unrelated text near 0.77 cosine, so nomic's floors (0.25 relevance) would filter nothing and 0.92 would merge
 * near-misses. Values carried across by quantile on sophi-model's multilingual recall set
 * (sophi-model `recall/calibrate.py`, run 2026-12-19). Checked there: relevance floor and margin by a PalaceWalker
 * replay (recall 0.98, 8 kept per query). The sensitive/restricted values and repetitionThreshold are quantile-mapped
 * but not replayed, and the merge count matches by construction, so treat those as first estimates.
 * Measured with llama-server Q8_0, mean pooling: a server that pools differently shifts the scores.
 * Unknown models, nomic included, keep the defaults.
 */
fun JanesPalaceConfig.forEmbedder(model: String): JanesPalaceConfig =
    if ("multilingual-e5-large-instruct" !in model.lowercase()) this
    else copy(
        relevanceFloor = 0.641, sensitiveFloor = 0.698, restrictedFloor = 0.795,
        relevanceMargin = 0.024, sensitiveMargin = 0.057,
        mergeThreshold = 0.953, repetitionThreshold = 0.887,
        queryPrefix = "Instruct: Given a question, retrieve the memory that answers it\nQuery: "
    )
