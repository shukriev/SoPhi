package dev.sophi.core.tools

internal val STOP_WORDS: Set<String> = setOf(
    "a", "an", "and", "are", "as", "at", "be", "by", "can", "could", "do", "for", "from", "get",
    "give", "help", "how", "i", "in", "is", "it", "me", "my", "of", "on", "or", "please", "some",
    "that", "the", "this", "to", "use", "want", "what", "with", "would", "you", "your",
)

private val SPLIT = Regex("[^\\p{L}\\p{N}]+")

/** Lowercase whole words of [text], without stop words, each stemmed. */
fun searchWords(text: String): Set<String> =
    text.lowercase().split(SPLIT)
        .filter { it.length >= 2 && it !in STOP_WORDS }
        .map { stem(it) }
        .toSet()

/** Crude suffix strip; keeps the result at three letters or more. */
fun stem(word: String): String {
    val stripped = when {
        word.endsWith("ing") -> word.dropLast(3)
        word.endsWith("ed") -> word.dropLast(2)
        word.endsWith("es") && word.dropLast(2).let { it.endsWith("sh") || it.endsWith("ch") || it.endsWith("x") || it.endsWith("ss") } -> word.dropLast(2)
        word.endsWith("s") && !word.endsWith("ss") && !word.endsWith("us") -> word.dropLast(1)
        else -> word
    }
    return if (stripped.length >= 3) stripped else word
}
