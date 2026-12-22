package dev.sophi.artifacts.kinds

import java.util.concurrent.TimeUnit
import java.util.regex.PatternSyntaxException

/**
 * Gateway conditions: `${step.result}` and `${step.answer}`, "strings", numbers; `== != < <= > >=` (as numbers when both
 * sides are numbers), `contains`, `matches` (a Java regex found anywhere, 100 ms at most); `and or not ( )`. A value on its
 * own is true unless it is empty, "false", "no" or "0". Never code: nothing here can call out.
 */
object Expr {
    const val MAX_CHARS = 500
    private const val REGEX_MS = 100L

    sealed interface Node
    sealed interface Operand
    data class Var(val step: String, val field: String) : Operand
    data class Lit(val value: String) : Operand
    data class Or(val left: Node, val right: Node) : Node
    data class And(val left: Node, val right: Node) : Node
    data class Not(val node: Node) : Node
    data class Cmp(val op: String, val left: Operand, val right: Operand) : Node
    data class Truthy(val operand: Operand) : Node

    class ParseError(message: String) : IllegalArgumentException(message)

    fun parse(text: String): Result<Node> = runCatching {
        if (text.length > MAX_CHARS) throw ParseError("is over $MAX_CHARS characters")
        Parser(text).run { expr().also { if (pos < toks.size) fail(toks[pos], "unexpected \"${toks[pos].text}\"") } }
    }

    fun eval(node: Node, vars: Map<String, String>): Boolean = when (node) {
        is Or -> eval(node.left, vars) || eval(node.right, vars)
        is And -> eval(node.left, vars) && eval(node.right, vars)
        is Not -> !eval(node.node, vars)
        is Truthy -> value(node.operand, vars).trim().lowercase() !in setOf("", "false", "no", "0")
        is Cmp -> compare(node.op, value(node.left, vars), value(node.right, vars))
    }

    /** Texts standing alone inside `or`/`and` (`... or "bug"`): always true, never what was meant. */
    fun bareTexts(node: Node): List<String> = when (node) {
        is Or -> listOf(node.left, node.right).flatMap { if (it is Truthy && it.operand is Lit) listOf((it.operand as Lit).value) else bareTexts(it) }
        is And -> listOf(node.left, node.right).flatMap { if (it is Truthy && it.operand is Lit) listOf((it.operand as Lit).value) else bareTexts(it) }
        is Not -> bareTexts(node.node)
        else -> emptyList()
    }

    /** The first `${step.field}` [node] reads, as written. */
    fun firstVar(node: Node): String? = when (node) {
        is Or -> firstVar(node.left) ?: firstVar(node.right)
        is And -> firstVar(node.left) ?: firstVar(node.right)
        is Not -> firstVar(node.node)
        is Truthy -> (node.operand as? Var)?.let { "${'$'}{${it.step}.${it.field}}" }
        is Cmp -> listOf(node.left, node.right).filterIsInstance<Var>().firstOrNull()?.let { "${'$'}{${it.step}.${it.field}}" }
    }

    /** The step ids [node] reads. */
    fun vars(node: Node): Set<String> = when (node) {
        is Or -> vars(node.left) + vars(node.right)
        is And -> vars(node.left) + vars(node.right)
        is Not -> vars(node.node)
        is Truthy -> listOf(node.operand).filterIsInstance<Var>().map { it.step }.toSet()
        is Cmp -> listOf(node.left, node.right).filterIsInstance<Var>().map { it.step }.toSet()
    }

    private fun value(o: Operand, vars: Map<String, String>) = when (o) {
        is Lit -> o.value
        is Var -> vars["${o.step}.${o.field}"] ?: ""
    }

    private fun compare(op: String, a: String, b: String): Boolean {
        when (op) {
            "contains" -> return a.contains(b)
            "matches" -> return find(b, a)
        }
        val x = a.trim().toBigDecimalOrNull()
        val y = b.trim().toBigDecimalOrNull()
        val c = if (x != null && y != null) x.compareTo(y) else a.compareTo(b)
        return when (op) {
            "==" -> c == 0; "!=" -> c != 0; "<" -> c < 0; "<=" -> c <= 0; ">" -> c > 0; else -> c >= 0
        }
    }

    /** A regex search that gives up (false) after [REGEX_MS]: the input checks the clock on every read. */
    private fun find(regex: String, input: String): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(REGEX_MS)
        class Timed(val s: CharSequence) : CharSequence by s {
            override fun get(index: Int): Char {
                if (System.nanoTime() > deadline) throw TimedOut()
                return s[index]
            }
            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = Timed(s.subSequence(startIndex, endIndex))
            override fun toString() = s.toString()
        }
        return try { Regex(regex).containsMatchIn(Timed(input)) } catch (_: TimedOut) { false } catch (_: PatternSyntaxException) { false }
    }
    private class TimedOut : RuntimeException(null, null, false, false)

    private data class Tok(val kind: String, val text: String, val col: Int)

    private class Parser(val src: String) {
        val toks = tokens()
        var pos = 0

        fun fail(at: Int, why: String): Nothing = throw ParseError("at column $at: $why")
        fun fail(t: Tok, why: String): Nothing = fail(t.col, why)
        val end get() = src.length + 1
        fun peek(): Tok? = toks.getOrNull(pos)
        fun word(w: String) = peek()?.let { it.kind == "word" && it.text == w } == true

        fun expr(): Node {
            var n = and()
            while (word("or")) { pos++; n = Or(n, and()) }
            return n
        }
        fun and(): Node {
            var n = not()
            while (word("and")) { pos++; n = And(n, not()) }
            return n
        }
        fun not(): Node = if (word("not")) { pos++; Not(not()) } else primary()
        fun primary(): Node {
            val t = peek() ?: fail(end, "a value is missing")
            if (t.kind == "(") {
                pos++
                val n = expr()
                if (peek()?.kind != ")") fail(peek()?.col ?: end, "\")\" is missing")
                pos++
                return n
            }
            val left = operand()
            val op = peek()?.takeIf { it.kind == "op" || it.kind == "word" && it.text in setOf("contains", "matches") } ?: return Truthy(left)
            pos++
            return Cmp(op.text, left, operand())
        }
        fun operand(): Operand {
            val t = peek() ?: fail(end, "a value is missing")
            pos++
            return when (t.kind) {
                "var" -> {
                    val m = Regex("^\\$\\{([A-Za-z0-9_-]{1,40})\\.(result|answer)}$").matchEntire(t.text)
                        ?: fail(t, "\"${t.text}\" must be \${<step id>.result} or \${<step id>.answer}")
                    Var(m.groupValues[1], m.groupValues[2])
                }
                "str", "num" -> Lit(t.text)
                else -> fail(t, "expected a value, found \"${t.text}\"")
            }
        }

        fun tokens(): List<Tok> {
            val out = mutableListOf<Tok>()
            var i = 0
            while (i < src.length) {
                val c = src[i]
                val col = i + 1
                when {
                    c.isWhitespace() -> i++
                    c == '(' || c == ')' -> { out += Tok(c.toString(), c.toString(), col); i++ }
                    c == '$' -> {
                        val close = src.indexOf('}', i)
                        if (!src.startsWith("\${", i) || close < 0) fail(col, "a \${…} is not closed")
                        out += Tok("var", src.substring(i, close + 1), col); i = close + 1
                    }
                    c == '"' -> {
                        val sb = StringBuilder()
                        var j = i + 1
                        while (true) {
                            if (j >= src.length) fail(col, "a string is not closed")
                            val d = src[j]
                            if (d == '"') break
                            if (d == '\\' && j + 1 < src.length) { sb.append(src[j + 1]); j += 2 } else { sb.append(d); j++ }
                        }
                        out += Tok("str", sb.toString(), col); i = j + 1
                    }
                    c in '0'..'9' || c == '-' && src.getOrNull(i + 1)?.let { it in '0'..'9' } == true -> {
                        val m = Regex("-?\\d+(\\.\\d+)?").find(src, i)!!
                        out += Tok("num", m.value, col); i += m.value.length
                    }
                    c in "=!<>" -> {
                        val two = src.substring(i, minOf(i + 2, src.length))
                        val op = if (two in setOf("==", "!=", "<=", ">=")) two else if (c in "<>") c.toString() else fail(col, "\"$c\" is not an operator (use == or !=)")
                        out += Tok("op", op, col); i += op.length
                    }
                    c in 'a'..'z' || c in 'A'..'Z' -> {
                        val w = Regex("[A-Za-z]+").find(src, i)!!.value
                        if (w !in setOf("and", "or", "not", "contains", "matches")) fail(col, "unknown word \"$w\" (quote text, use \${<step id>.result} for a value)")
                        out += Tok("word", w, col); i += w.length
                    }
                    else -> fail(col, "unexpected \"$c\"")
                }
            }
            return out
        }
    }
}
