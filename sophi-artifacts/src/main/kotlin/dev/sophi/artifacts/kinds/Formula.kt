package dev.sophi.artifacts.kinds

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import kotlin.math.abs
import kotlin.math.pow

/** A computed cell. [Err] codes: #CYCLE #REF #DIV0 #NAME #VALUE #NUM, and #DEPTH for a chain over [MAX_DEPTH] cells or an evaluation too deep. */
sealed interface CellValue {
    data class Num(val v: Double) : CellValue
    data class Text(val v: String) : CellValue
    data class Bool(val v: Boolean) : CellValue
    data class Err(val code: String) : CellValue
    data object Empty : CellValue
}

/** How many cells deep one formula may reach through others before it gives #DEPTH (keeps the stack bounded). */
const val MAX_DEPTH = 500

/** How many operators, signs, brackets and functions one formula may hold (keeps parsing and evaluation bounded). */
const val MAX_OPERATORS = 250

/** How deep one evaluation may go, across cells and inside formulas, before it gives #DEPTH. */
private const val MAX_EVAL_DEPTH = 1000

private val NUMBER = Regex("^[+-]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][+-]?\\d+)?$")
private val CELL = Regex("^\\$?([A-Za-z]{1,3})\\$?(\\d+)$")
private val FUNCTIONS = mapOf(
    "SUM" to 1..255, "AVERAGE" to 1..255, "MIN" to 1..255, "MAX" to 1..255, "COUNT" to 1..255, "COUNTA" to 1..255,
    "ROUND" to 2..2, "IF" to 2..3, "ABS" to 1..1,
)

/** Column letters for a 0-based index: 0 → A, 26 → AA. */
fun columnLetters(i: Int): String = if (i < 26) ('A' + i).toString() else columnLetters(i / 26 - 1) + ('A' + i % 26)

/** `B4` → (column 1, row 4); null when it isn't a cell name. Row 1 is the column names. */
fun cellAt(name: String): Pair<Int, Int>? {
    val m = CELL.matchEntire(name) ?: return null
    val col = m.groupValues[1].uppercase().fold(0) { n, c -> n * 26 + (c - 'A' + 1) } - 1
    return col to m.groupValues[2].toInt()
}

/** A number as the formula language turns it into text: 15 significant digits, written as JavaScript writes numbers. */
fun numText(x: Double): String {
    if (x == 0.0) return "0"
    val bd = BigDecimal(abs(x)).round(MathContext(15, RoundingMode.HALF_UP)).stripTrailingZeros()
    val digits = bd.unscaledValue().toString()
    val k = digits.length
    val n = k - bd.scale()
    val s = when {
        n in k..21 -> digits + "0".repeat(n - k)
        n in 1..21 -> digits.substring(0, n) + "." + digits.substring(n)
        n in -5..0 -> "0." + "0".repeat(-n) + digits
        else -> {
            val e = n - 1
            digits[0] + (if (k > 1) "." + digits.substring(1) else "") + "e" + (if (e >= 0) "+" else "-") + abs(e)
        }
    }
    return if (x < 0) "-$s" else s
}

private sealed interface FormulaExpr {
    data class Lit(val v: CellValue) : FormulaExpr
    data class Ref(val col: Int, val row: Int) : FormulaExpr
    data class Range(val c1: Int, val r1: Int, val c2: Int, val r2: Int) : FormulaExpr
    data class Neg(val e: FormulaExpr) : FormulaExpr
    data class Bin(val op: String, val a: FormulaExpr, val b: FormulaExpr) : FormulaExpr
    data class Call(val name: String, val args: List<FormulaExpr>) : FormulaExpr
}

/** [code] is what the cell shows (#NAME for an unknown name, else #VALUE); [message] is for the one who wrote it. */
private class ParseError(val code: String, message: String) : Exception(message)

private class Parser(private val s: String) {
    private var i = 0
    private var ops = 0

    fun parse(): FormulaExpr {
        val e = compare()
        skip()
        if (i < s.length) fail("unexpected \"${s[i]}\" at ${i + 2}")
        return e
    }

    private fun fail(msg: String, code: String = "#VALUE"): Nothing = throw ParseError(code, msg)
    private fun skip() { while (i < s.length && s[i] == ' ') i++ }
    private fun peek(vararg ops: String): String? { skip(); return ops.firstOrNull { s.startsWith(it, i) } }
    private fun eat(vararg ops: String): String? = peek(*ops)?.also { i += it.length }
    private fun op(o: String?): String? = o?.also {
        if (++ops > MAX_OPERATORS) fail("the formula has over $MAX_OPERATORS operators, brackets and functions; split it over more cells")
    }

    private fun compare(): FormulaExpr {
        var a = concat()
        while (true) a = FormulaExpr.Bin(op(eat("<>", "<=", ">=", "=", "<", ">")) ?: return a, a, concat())
    }
    private fun concat(): FormulaExpr {
        var a = add()
        while (true) a = FormulaExpr.Bin(op(eat("&")) ?: return a, a, add())
    }
    private fun add(): FormulaExpr {
        var a = mul()
        while (true) a = FormulaExpr.Bin(op(eat("+", "-")) ?: return a, a, mul())
    }
    private fun mul(): FormulaExpr {
        var a = pow()
        while (true) a = FormulaExpr.Bin(op(eat("*", "/")) ?: return a, a, pow())
    }
    private fun pow(): FormulaExpr {
        var a = unary()
        while (true) a = FormulaExpr.Bin(op(eat("^")) ?: return a, a, unary())
    }
    private fun unary(): FormulaExpr = when (op(eat("-", "+"))) {
        "-" -> FormulaExpr.Neg(unary())
        "+" -> unary()
        else -> primary()
    }

    private fun primary(): FormulaExpr {
        skip()
        if (i >= s.length) fail("the formula ends too early")
        val c = s[i]
        if (c == '(') {
            op("(")
            i++
            val e = compare()
            if (eat(")") == null) fail("a \"(\" is not closed")
            return e
        }
        if (c == '"') {
            val out = StringBuilder()
            i++
            while (true) {
                if (i >= s.length) fail("a text in quotes is not closed")
                if (s[i] == '"') {
                    if (i + 1 < s.length && s[i + 1] == '"') { out.append('"'); i += 2; continue }
                    i++
                    return FormulaExpr.Lit(CellValue.Text(out.toString()))
                }
                out.append(s[i++])
            }
        }
        if (c.isDigit() || c == '.') {
            val m = Regex("\\d*\\.?\\d*([eE][+-]?\\d+)?").matchAt(s, i)!!.value
            val v = m.toDoubleOrNull() ?: fail("\"$m\" is not a number")
            i += m.length
            return FormulaExpr.Lit(CellValue.Num(v))
        }
        if (c.isLetter() || c == '$') {
            val word = Regex("[\$A-Za-z][\$A-Za-z0-9_.]*").matchAt(s, i)!!.value
            i += word.length
            if (op(peek("(")) != null) return call(word.uppercase())
            val at = cellAt(word)
            if (at != null) {
                if (eat(":") == null) return FormulaExpr.Ref(at.first, at.second)
                skip()
                val end = Regex("[\$A-Za-z0-9]+").matchAt(s, i)?.value?.let { w -> cellAt(w)?.also { i += w.length } }
                    ?: fail("a range needs a cell after \":\", like A2:A9")
                return FormulaExpr.Range(minOf(at.first, end.first), minOf(at.second, end.second), maxOf(at.first, end.first), maxOf(at.second, end.second))
            }
            return when (word.uppercase()) {
                "TRUE" -> FormulaExpr.Lit(CellValue.Bool(true))
                "FALSE" -> FormulaExpr.Lit(CellValue.Bool(false))
                else -> fail("unknown name \"$word\"; use cells like B2 or ranges like B2:B9", "#NAME")
            }
        }
        fail("unexpected \"$c\" at ${i + 2}")
    }

    private fun call(name: String): FormulaExpr {
        val arity = FUNCTIONS[name] ?: fail("unknown function $name; use ${FUNCTIONS.keys.joinToString()}", "#NAME")
        eat("(")
        val args = mutableListOf<FormulaExpr>()
        if (eat(")") == null) {
            do args += compare() while (eat(",") != null)
            if (eat(")") == null) fail("$name( is not closed")
        }
        if (args.size !in arity) {
            val want = if (arity.first == arity.last) "${arity.first}" else if (arity.last == 255) "at least ${arity.first}" else "${arity.first} or ${arity.last}"
            fail("$name takes $want values, got ${args.size}")
        }
        return FormulaExpr.Call(name, args)
    }
}

private fun parse(formula: String): FormulaExpr = Parser(formula.removePrefix("=")).parse()

/** Excel-style rounding, half away from zero, on the number's shortest decimal form. */
private fun round(x: Double, n: Int): Double = BigDecimal.valueOf(x).setScale(n, RoundingMode.HALF_UP).toDouble().let { if (it == 0.0) 0.0 else it }

/** The formula language. One engine here (validation, export, read-back) and one in formula.js (the page). */
object Formula {
    /** What's wrong with [formula] (text starting with "="), or null when it parses. */
    /** The cells a formula reads, (column, row) as [cellAt] gives them, ranges by their far corner; empty if it doesn't parse. */
    fun reach(formula: String): List<Pair<Int, Int>> = try { reach(parse(formula)) } catch (_: ParseError) { emptyList() }

    private fun reach(e: FormulaExpr): List<Pair<Int, Int>> = when (e) {
        is FormulaExpr.Lit -> emptyList()
        is FormulaExpr.Ref -> listOf(e.col to e.row)
        is FormulaExpr.Range -> listOf(e.c2 to e.r2)
        is FormulaExpr.Neg -> reach(e.e)
        is FormulaExpr.Bin -> reach(e.a) + reach(e.b)
        is FormulaExpr.Call -> e.args.flatMap { reach(it) }
    }

    fun problem(formula: String): String? = try { parse(formula); null } catch (e: ParseError) { e.message }

    /** Every data row's computed values (sheet rows 2, 3, …). */
    fun evaluate(sheet: Sheet): List<List<CellValue>> = Evaluator(sheet).all()
}

private class Evaluator(private val sheet: Sheet) {
    private val width = sheet.columns.size
    private val height = sheet.rows.size + 1 // sheet rows, counting the names in row 1
    private val memo = HashMap<Pair<Int, Int>, CellValue>()
    private val stack = ArrayList<Pair<Int, Int>>()
    private val inCycle = HashSet<Pair<Int, Int>>()
    private var depth = 0

    fun all(): List<List<CellValue>> = sheet.rows.indices.map { r -> (0 until width).map { c -> cell(c, r + 2) } }

    private fun cell(col: Int, row: Int): CellValue {
        val key = col to row
        memo[key]?.let { return it }
        val onStack = stack.indexOf(key)
        if (onStack >= 0) {
            inCycle.addAll(stack.subList(onStack, stack.size))
            return CellValue.Err("#CYCLE")
        }
        if (stack.size >= MAX_DEPTH) return CellValue.Err("#DEPTH")
        val text = if (row == 1) sheet.columns[col].name else sheet.rows[row - 2].getOrElse(col) { "" }
        stack += key
        var v = if (text.startsWith("=")) {
            try { top(value(parse(text))) } catch (e: ParseError) { CellValue.Err(e.code) }
        } else plain(text)
        stack.removeLast()
        if (key in inCycle) v = CellValue.Err("#CYCLE")
        memo[key] = v
        return v
    }

    private fun top(v: CellValue) = if (v == CellValue.Empty) CellValue.Num(0.0) else v

    private fun plain(text: String): CellValue = when {
        text.isEmpty() -> CellValue.Empty
        NUMBER.matches(text) -> CellValue.Num(text.toDouble())
        else -> CellValue.Text(text)
    }

    private fun inSheet(col: Int, row: Int) = col in 0 until width && row in 1..height

    private fun value(e: FormulaExpr): CellValue {
        if (depth >= MAX_EVAL_DEPTH) return CellValue.Err("#DEPTH")
        depth++
        try {
            return when (e) {
                is FormulaExpr.Lit -> e.v
                is FormulaExpr.Ref -> if (inSheet(e.col, e.row)) cell(e.col, e.row) else CellValue.Err("#REF")
                is FormulaExpr.Range -> CellValue.Err("#VALUE")
                is FormulaExpr.Neg -> when (val v = num(value(e.e))) { is CellValue.Num -> CellValue.Num(-v.v); else -> v }
                is FormulaExpr.Bin -> binary(e)
                is FormulaExpr.Call -> call(e)
            }
        } finally {
            depth--
        }
    }

    private fun num(v: CellValue): CellValue = when (v) {
        is CellValue.Num, is CellValue.Err -> v
        is CellValue.Bool -> CellValue.Num(if (v.v) 1.0 else 0.0)
        CellValue.Empty -> CellValue.Num(0.0)
        is CellValue.Text -> if (NUMBER.matches(v.v)) CellValue.Num(v.v.toDouble()) else CellValue.Err("#VALUE")
    }

    private fun text(v: CellValue): String = when (v) {
        is CellValue.Num -> numText(v.v)
        is CellValue.Bool -> if (v.v) "TRUE" else "FALSE"
        is CellValue.Text -> v.v
        else -> ""
    }

    private fun finite(x: Double): CellValue = if (x.isFinite()) CellValue.Num(x) else CellValue.Err("#NUM")

    private fun binary(e: FormulaExpr.Bin): CellValue {
        val a = value(e.a)
        if (a is CellValue.Err) return a
        val b = value(e.b)
        if (b is CellValue.Err) return b
        if (e.op == "&") return CellValue.Text(text(a) + text(b))
        if (e.op in setOf("=", "<>", "<", "<=", ">", ">=")) {
            val c = compare(a, b)
            return CellValue.Bool(when (e.op) { "=" -> c == 0; "<>" -> c != 0; "<" -> c < 0; "<=" -> c <= 0; ">" -> c > 0; else -> c >= 0 })
        }
        val x = num(a) as? CellValue.Num ?: return num(a)
        val y = num(b) as? CellValue.Num ?: return num(b)
        return when (e.op) {
            "+" -> finite(x.v + y.v)
            "-" -> finite(x.v - y.v)
            "*" -> finite(x.v * y.v)
            "/" -> if (y.v == 0.0) CellValue.Err("#DIV0") else finite(x.v / y.v)
            else -> finite(x.v.pow(y.v))
        }
    }

    /** Excel's order: numbers < text < booleans; text without case; an empty cell is 0, "" or FALSE to match. */
    private fun compare(a0: CellValue, b0: CellValue): Int {
        fun blankAs(other: CellValue) = when (other) {
            is CellValue.Text -> CellValue.Text("")
            is CellValue.Bool -> CellValue.Bool(false)
            else -> CellValue.Num(0.0)
        }
        val a = if (a0 == CellValue.Empty) blankAs(b0) else a0
        val b = if (b0 == CellValue.Empty) blankAs(a) else b0
        fun rank(v: CellValue) = when (v) { is CellValue.Num -> 0; is CellValue.Text -> 1; else -> 2 }
        if (rank(a) != rank(b)) return rank(a).compareTo(rank(b))
        return when (a) {
            is CellValue.Num -> a.v.compareTo((b as CellValue.Num).v)
            is CellValue.Text -> a.v.lowercase().compareTo((b as CellValue.Text).v.lowercase())
            else -> (a as CellValue.Bool).v.compareTo((b as CellValue.Bool).v)
        }
    }

    /** Values a list function reads: cells of a ref or range as they are ([fromCells] true), other args computed. */
    private fun args(args: List<FormulaExpr>): List<Pair<CellValue, Boolean>> = args.flatMap { a ->
        when (a) {
            is FormulaExpr.Ref -> listOf((if (inSheet(a.col, a.row)) cell(a.col, a.row) else CellValue.Err("#REF")) to true)
            is FormulaExpr.Range -> {
                if (!inSheet(a.c1, a.r1) || !inSheet(a.c2, a.r2)) listOf(CellValue.Err("#REF") to true)
                else (a.r1..a.r2).flatMap { r -> (a.c1..a.c2).map { c -> cell(c, r) to true } }
            }
            else -> listOf(value(a) to false)
        }
    }

    /** The numbers a SUM-like function takes: numbers from cells, anything number-like given directly. */
    private fun numbers(list: List<Pair<CellValue, Boolean>>): Pair<List<Double>, CellValue.Err?> {
        val out = ArrayList<Double>()
        for ((v, fromCells) in list) {
            if (v is CellValue.Err) return out to v
            if (fromCells) { if (v is CellValue.Num) out += v.v; continue }
            when (val n = num(v)) { is CellValue.Num -> out += n.v; is CellValue.Err -> return out to n; else -> {} }
        }
        return out to null
    }

    private fun call(e: FormulaExpr.Call): CellValue {
        when (e.name) {
            "IF" -> {
                val c = value(e.args[0])
                val yes = when (c) {
                    is CellValue.Err -> return c
                    is CellValue.Bool -> c.v
                    is CellValue.Num -> c.v != 0.0
                    CellValue.Empty -> false
                    is CellValue.Text -> return CellValue.Err("#VALUE")
                }
                return if (yes) value(e.args[1]) else e.args.getOrNull(2)?.let { value(it) } ?: CellValue.Bool(false)
            }
            "ROUND", "ABS" -> {
                val x = num(value(e.args[0])) as? CellValue.Num ?: return num(value(e.args[0]))
                if (e.name == "ABS") return CellValue.Num(abs(x.v))
                val n = num(value(e.args[1])) as? CellValue.Num ?: return num(value(e.args[1]))
                return finite(round(x.v, n.v.toInt()))
            }
            "COUNT" -> return CellValue.Num(args(e.args).count { (v, fromCells) ->
                if (fromCells) v is CellValue.Num else v !is CellValue.Err && num(v) is CellValue.Num
            }.toDouble())
            "COUNTA" -> return CellValue.Num(args(e.args).count { it.first != CellValue.Empty }.toDouble())
        }
        val (xs, err) = numbers(args(e.args))
        if (err != null) return err
        return when (e.name) {
            "SUM" -> finite(xs.sum())
            "AVERAGE" -> if (xs.isEmpty()) CellValue.Err("#DIV0") else finite(xs.sum() / xs.size)
            "MIN" -> CellValue.Num(xs.minOrNull() ?: 0.0)
            else -> CellValue.Num(xs.maxOrNull() ?: 0.0)
        }
    }
}
