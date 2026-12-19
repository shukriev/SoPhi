package dev.sophi.memory.jane

/**
 * Similarity thresholds and query instruction for a memory embedder whose scores sit on another scale than
 * nomic-embed-text, the model [JanesPalaceConfig]'s defaults were tuned on. multilingual-e5-large-instruct packs
 * unrelated text near 0.77 cosine, so nomic's floors (0.25 relevance) would filter nothing and 0.92 would merge
 * near-misses. Values carried across by quantile on sophi-model's multilingual recall set
 * (sophi-model `recall/calibrate.py`, run 2026-12-19): same merges, same recall survivors per query.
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
