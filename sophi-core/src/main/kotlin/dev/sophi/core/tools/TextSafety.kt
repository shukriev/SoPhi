package dev.sophi.core.tools

private val CSI = Regex("\u001b\\[[0-9;?]*[ -/]*[@-~]")
private val OSC = Regex("\u001b\\][^\u0007\u001b]*(\u0007|\u001b\\\\)?")
private val CHARSET = Regex("\u001b[()][0-9A-Za-z]")
private val BARE_ESC = Regex("\u001b.?")
private val CTRL = Regex("[\u0000-\u001f\u007f]")
private val SPACES = Regex("\\s+")

private fun noEscapes(s: String) = s.replace(CSI, "").replace(OSC, "").replace(CHARSET, "").replace(BARE_ESC, "")

/** One printable line, nothing else changed: terminal escapes gone, tabs as spaces, CR and other controls dropped (a newline stays). */
fun sanitize(s: String): String = noEscapes(s).replace('\t', ' ').replace("\r", "").replace(CTRL, "")

/** Model- or service-supplied text on one row: a newline becomes a space, control codes go, spacing is kept. */
fun modelLine(s: String): String = sanitize(s.replace("\r\n", " ").replace('\n', ' '))

/** [sanitize] plus whitespace runs (a newline too) collapsed to one space, trimmed. */
fun oneLine(s: String): String = noEscapes(s).replace('\t', ' ').replace("\r", "").replace(SPACES, " ").replace(CTRL, "").trim()
