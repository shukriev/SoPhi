package dev.sophi.core.agent

private val WORD = Regex("[\\p{L}\\p{N}]+")

/** A reply repeating at least this many words of the system prompt in a row is a leak. */
const val PROMPT_LEAK_WORDS = 20

/**
 * The longest run of [systemPrompt]'s words that [reply] repeats verbatim (case, punctuation and spacing ignored),
 * or null when it is shorter than [minWords].
 * ponytail: a map of every [minWords]-word window of the prompt, rebuilt per reply; cache it per prompt if it shows.
 */
fun promptLeak(systemPrompt: String, reply: String, minWords: Int = PROMPT_LEAK_WORDS): Int? {
    fun words(s: String) = WORD.findAll(s).map { it.value.lowercase() }.toList()
    val p = words(systemPrompt)
    val r = words(reply)
    if (p.size < minWords || r.size < minWords) return null
    val starts = HashMap<List<String>, MutableList<Int>>()
    for (j in 0..p.size - minWords) starts.getOrPut(p.subList(j, j + minWords)) { mutableListOf() } += j
    var best = 0
    for (i in 0..r.size - minWords) {
        for (j in starts[r.subList(i, i + minWords)] ?: continue) {
            var n = minWords
            while (i + n < r.size && j + n < p.size && r[i + n] == p[j + n]) n++
            best = maxOf(best, n)
        }
    }
    return best.takeIf { it >= minWords }
}
