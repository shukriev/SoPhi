package dev.sophi.core.privacy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One personal-data pattern: [type] is `email`, `phone`, `iban`, `card` or `national_id`; [valid] confirms a match. */
private class Pii(val type: String, val regex: Regex, val valid: (String) -> Boolean = { true })

private fun digits(s: String) = s.filter(Char::isDigit)

/** ISO 7064 mod 97: the first four chars move to the end, letters become 10..35, the number mod 97 is 1. */
private fun ibanValid(raw: String): Boolean {
    val s = raw.replace(" ", "")
    if (s.length !in 15..34) return false
    var rem = 0
    for (c in s.substring(4) + s.take(4)) {
        val v = if (c.isDigit()) c - '0' else c - 'A' + 10
        rem = (if (v >= 10) rem * 100 + v else rem * 10 + v) % 97
    }
    return rem == 1
}

private fun luhn(d: String): Boolean = d.reversed().mapIndexed { i, c ->
    val n = c - '0'
    if (i % 2 == 1) (n * 2).let { if (it > 9) it - 9 else it } else n
}.sum() % 10 == 0

private fun cardValid(raw: String): Boolean = digits(raw).let { it.length in 13..19 && it[0] in '2'..'6' && luhn(it) }

/** Bulgarian EGN: YYMMDD (month +20 for 1800s, +40 for 2000s), 3 digits, a weighted mod-11 check digit. */
private fun egnValid(d: String): Boolean {
    val mm = d.substring(2, 4).toInt()
    val (month, year) = when (mm) {
        in 1..12 -> mm to 1900
        in 21..32 -> mm - 20 to 1800
        in 41..52 -> mm - 40 to 2000
        else -> return false
    }
    val ok = runCatching { java.time.LocalDate.of(year + d.take(2).toInt(), month, d.substring(4, 6).toInt()) }.isSuccess
    val weights = intArrayOf(2, 4, 8, 5, 10, 9, 7, 3, 6)
    val check = weights.indices.sumOf { (d[it] - '0') * weights[it] } % 11 % 10
    return ok && check == d[9] - '0'
}

private fun dniValid(s: String): Boolean = "TRWAGMYFPDXBNJZSQVHLCKE"[digits(s).toInt() % 23] == s.last()

// Phones never use '.', ':' or '/' here, so dates, times, versions and IPs stay; a run joined to one of those, or to a
// further digit group, is not a phone. A sentence's '.' or ',' after it is fine.
private const val NOT_BEFORE = "(?<![\\w+/:#-])(?<!\\d[.,])"
private const val NOT_AFTER = "(?![\\w/:-]|[.,]\\d|[ -]\\d)"

// Checksummed types first, so a looser phone pattern never takes an IBAN, card or ID.
private val PATTERNS = listOf(
    Pii("iban", Regex("\\b[A-Z]{2}\\d{2}(?: ?[A-Z0-9]{4}){2,7}(?: ?[A-Z0-9]{1,3})?\\b"), ::ibanValid),
    Pii("card", Regex("(?<![\\w-])(?:\\d{13,19}|\\d{4}(?:[ -]\\d{4}){2,3}(?:[ -]\\d{1,3})?|\\d{4}[ -]\\d{6}[ -]\\d{5})(?![\\w-])"), ::cardValid),
    Pii("national_id", Regex("(?<![\\w+-])\\d{10}(?![\\w-])"), ::egnValid),
    Pii("national_id", Regex("(?<![\\w-])\\d{8}-?[A-Z](?!\\w)"), ::dniValid),
    Pii("national_id", Regex("(?<![\\w-])(?!000|666|9)\\d{3}-(?!00)\\d{2}-(?!0000)\\d{4}(?![\\w-])")),
    Pii("national_id", Regex("(?<!\\w)(?!BG|GB|KN|NK|NT|TN|ZZ)[A-CEGHJ-PR-TW-Z][A-CEGHJ-NPR-TW-Z] ?\\d{2} ?\\d{2} ?\\d{2} ?[A-D](?!\\w)")),
    Pii("email", Regex("(?<![\\w.%+-])[A-Za-z0-9][A-Za-z0-9._%+-]*@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*\\.[A-Za-z]{2,}(?![\\w-])")),
    // International: + or 00, then 8-15 digits; the 00 form needs a separator, so a padded order number stays.
    Pii("phone", Regex("$NOT_BEFORE(?:\\+|00)[1-9]\\d{0,3}(?:[ -]?\\(?\\d{1,4}\\)?){2,6}$NOT_AFTER")) {
        digits(it.removePrefix("00")).length in 8..15 && (!it.startsWith("00") || it.any { c -> c == ' ' || c == '-' })
    },
    // National: a leading 0 (trunk prefix), 9-11 digits.
    Pii("phone", Regex("$NOT_BEFORE\\(?0\\d{1,4}\\)?(?:[ -]?\\d{2,4}){2,4}$NOT_AFTER")) { digits(it).length in 9..11 },
    // North American: (555) 123-4567 or 555-123-4567.
    Pii("phone", Regex("$NOT_BEFORE(?:\\([2-9]\\d{2}\\) ?|[2-9]\\d{2}[ -])\\d{3}[ -]\\d{4}$NOT_AFTER")),
)

// A JSON escape (\n, \t, \", \u00e9 ...) in raw JSON text: no value runs across one, so `\nanna@x.io` is `anna@x.io`.
// ponytail: plain text with a Windows path like `C:\new@x.io` splits there too; harmless, the rest is still masked.
private val ESCAPE = Regex("""\\(?:[nrtbf"/\\]|u[0-9a-fA-F]{4})""")

/** Replaces each piece of personal data in [text] with [label]`(type, value)`. */
fun maskPersonalData(text: String, label: (type: String, value: String) -> String): String {
    fun mask(part: String) = PATTERNS.fold(part) { out, p -> p.regex.replace(out) { m -> if (p.valid(m.value)) label(p.type, m.value) else m.value } }
    val out = StringBuilder()
    var from = 0
    for (e in ESCAPE.findAll(text)) {
        out.append(mask(text.substring(from, e.range.first))).append(e.value)
        from = e.range.last + 1
    }
    return out.append(mask(text.substring(from))).toString()
}

/** [maskPersonalData] on each string value of [json], so escapes stay intact; text that isn't JSON is masked as text. */
fun maskPersonalJson(json: String, label: (type: String, value: String) -> String): String {
    fun JsonElement.walk(): JsonElement = when (this) {
        is JsonObject -> JsonObject(mapValues { it.value.walk() })
        is JsonArray -> JsonArray(map { it.walk() })
        is JsonPrimitive -> if (isString) JsonPrimitive(maskPersonalData(content, label)) else this
    }
    val tree = runCatching { Json.parseToJsonElement(json) }.getOrNull() ?: return maskPersonalData(json, label)
    return tree.walk().toString()
}

/** The audit log's label: `[PII:email]`. */
fun auditPiiLabel(type: String, @Suppress("UNUSED_PARAMETER") value: String) = "[PII:$type]"
