package dev.sophi.artifacts.export

import dev.sophi.artifacts.kinds.Deny
import dev.sophi.artifacts.kinds.Flow
import dev.sophi.artifacts.kinds.Link
import dev.sophi.artifacts.kinds.Start
import dev.sophi.artifacts.kinds.Step
import dev.sophi.artifacts.kinds.first
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.w3c.dom.Element
import java.io.StringReader
import java.time.Duration
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.InputSource

const val BPMN_NS = "http://www.omg.org/spec/BPMN/20100524/MODEL"
const val SOPHI_NS = "https://sophiloop.com/schema/bpmn/1"

sealed interface Imported {
    data class Ok(val flow: Flow) : Imported
    /** [unsupported]: element names to remove, or one line saying why the file can't be read. */
    data class Refused(val unsupported: List<String>) : Imported
}

// Our own XML ids have a dot, which step ids can't, so they never clash with a step.
private const val PROCESS_ID = "flow.process"
private const val START_ID = "flow.start"
private fun linkId(i: Int) = "link.$i"
private fun errorId(step: String) = "$step.error"
private fun errorLinkId(step: String) = "$step.error.link"

/** BPMN 2.0 XML for [flow], with a diagram: [positions] (step id to box) or, when null, [layeredLayout]. */
fun toBpmn(flow: Flow, positions: Map<String, Pos>? = null): String {
    val pos = layeredLayout(flow) + positions.orEmpty().filterKeys { id -> flow.steps.any { it.id == id } }
    val first = flow.first()
    val defaults = flow.links.withIndex().filter { it.value.default }.associate { it.value.from to linkId(it.index) }
    val sb = StringBuilder()
    fun line(s: String) = sb.append(s).append('\n')
    line("""<?xml version="1.0" encoding="UTF-8"?>""")
    line("""<bpmn:definitions xmlns:bpmn="$BPMN_NS" xmlns:bpmndi="http://www.omg.org/spec/BPMN/20100524/DI" """ +
        """xmlns:dc="http://www.omg.org/spec/DD/20100524/DC" xmlns:di="http://www.omg.org/spec/DD/20100524/DI" """ +
        """xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xmlns:sophi="$SOPHI_NS" id="flow.definitions" """ +
        """targetNamespace="$SOPHI_NS" exporter="SoPhi" exporterVersion="1">""")
    line("""  <bpmn:process id="$PROCESS_ID" name="${esc(flow.name)}" isExecutable="true">""")
    val url = flow.start.url?.let { """ sophi:url="${esc(it)}"""" } ?: ""
    line("""    <bpmn:startEvent id="$START_ID"$url>""")
    when (flow.start.type) {
        "timer" -> line("""      <bpmn:timerEventDefinition><bpmn:timeCycle xsi:type="bpmn:tFormalExpression">${esc(flow.start.cron ?: "")}</bpmn:timeCycle></bpmn:timerEventDefinition>""")
        "watch" -> line("""      <bpmn:conditionalEventDefinition><bpmn:condition xsi:type="bpmn:tFormalExpression">page changed</bpmn:condition></bpmn:conditionalEventDefinition>""")
    }
    line("    </bpmn:startEvent>")
    for (s in flow.steps) {
        val a = StringBuilder(""" id="${s.id}" name="${esc(s.label)}"""")
        fun attr(name: String, v: String?) { if (v != null) a.append(""" $name="${esc(v)}"""") }
        if (s.retries > 0) attr("sophi:retries", s.retries.toString())
        when (s.type) {
            "agent" -> {
                attr("sophi:type", "agent"); attr("sophi:goal", s.goal); attr("sophi:deny", s.deny?.let { Json.encodeToString(ListSerializer(Deny.serializer()), it) })
                line("    <bpmn:task$a />")
            }
            "tool" -> { attr("sophi:tool", s.tool); attr("sophi:args", s.args?.toString()); line("    <bpmn:serviceTask$a />") }
            "user" -> {
                attr("sophi:question", s.question); attr("sophi:choices", s.choices?.let { c -> JsonArray(c.map { JsonPrimitive(it) }).toString() })
                line("    <bpmn:userTask$a />")
            }
            "exclusive" -> { attr("default", defaults[s.id]); line("    <bpmn:exclusiveGateway$a />") }
            "parallel" -> line("    <bpmn:parallelGateway$a />")
            "wait" -> {
                val timer = if (s.waitMinutes != null) "<bpmn:timeDuration xsi:type=\"bpmn:tFormalExpression\">PT${s.waitMinutes}M</bpmn:timeDuration>"
                    else "<bpmn:timeDate xsi:type=\"bpmn:tFormalExpression\">${esc(s.until ?: "")}</bpmn:timeDate>"
                line("    <bpmn:intermediateCatchEvent$a><bpmn:timerEventDefinition>$timer</bpmn:timerEventDefinition></bpmn:intermediateCatchEvent>")
            }
            else -> line("    <bpmn:endEvent$a />")
        }
        if (s.onError != null) {
            line("""    <bpmn:boundaryEvent id="${errorId(s.id)}" attachedToRef="${s.id}"><bpmn:errorEventDefinition /></bpmn:boundaryEvent>""")
        }
    }
    fun flowLine(id: String, from: String, to: String, l: Link?) {
        val a = StringBuilder(""" id="$id" sourceRef="$from" targetRef="$to"""")
        (l?.condition ?: l?.ask)?.let { a.append(""" name="${esc(it)}"""") }
        l?.ask?.let { a.append(""" sophi:ask="${esc(it)}"""") }
        val cond = l?.condition
        if (cond == null) line("    <bpmn:sequenceFlow$a />")
        else line("""    <bpmn:sequenceFlow$a><bpmn:conditionExpression xsi:type="bpmn:tFormalExpression">${esc(cond)}</bpmn:conditionExpression></bpmn:sequenceFlow>""")
    }
    if (first != null) flowLine("$START_ID.link", START_ID, first.id, null)
    flow.links.forEachIndexed { i, l -> flowLine(linkId(i), l.from, l.to, l) }
    flow.steps.filter { it.onError != null }.forEach { flowLine(errorLinkId(it.id), errorId(it.id), it.onError!!, null) }
    line("  </bpmn:process>")

    // The diagram (BPMN DI), so Camunda Modeler and bpmn.io draw it.
    val (sx, sy) = START_CENTRE
    val shapes = LinkedHashMap<String, Pos>()
    shapes[START_ID] = first?.let { pos[it.id] }?.let { Pos(it.x - RANK_GAP + it.w / 2 - 18, it.y + it.h / 2 - 18, 36.0, 36.0) }
        ?: Pos(sx - 18, sy - 18, 36.0, 36.0)
    for (s in flow.steps) {
        val p = pos.getValue(s.id)
        shapes[s.id] = p
        if (s.onError != null) shapes[errorId(s.id)] = Pos(p.x + p.w - 28, p.y + p.h - 18, 36.0, 36.0)
    }
    val bottom = shapes.values.maxOf { it.y + it.h }
    line("""  <bpmndi:BPMNDiagram id="flow.diagram">""")
    line("""    <bpmndi:BPMNPlane id="flow.plane" bpmnElement="$PROCESS_ID">""")
    for ((id, p) in shapes) {
        val marker = if (flow.steps.any { it.id == id && it.type == "exclusive" }) """ isMarkerVisible="true"""" else ""
        line("""      <bpmndi:BPMNShape id="$id.di" bpmnElement="$id"$marker><dc:Bounds x="${n(p.x)}" y="${n(p.y)}" width="${n(p.w)}" height="${n(p.h)}" /></bpmndi:BPMNShape>""")
    }
    fun edge(id: String, from: String, to: String) {
        val a = shapes.getValue(from)
        val b = shapes.getValue(to)
        val points = if (b.x > a.x + a.w / 2) {
            listOf(a.x + a.w to a.y + a.h / 2, b.x to b.y + b.h / 2)
        } else { // back or down: go round underneath
            val below = bottom + 40
            listOf(a.x + a.w / 2 to a.y + a.h, a.x + a.w / 2 to below, b.x + b.w / 2 to below, b.x + b.w / 2 to b.y + b.h)
        }
        line("""      <bpmndi:BPMNEdge id="$id.di" bpmnElement="$id">""" +
            points.joinToString("") { (x, y) -> """<di:waypoint x="${n(x)}" y="${n(y)}" />""" } + "</bpmndi:BPMNEdge>")
    }
    if (first != null) edge("$START_ID.link", START_ID, first.id)
    flow.links.forEachIndexed { i, l -> if (l.from in shapes && l.to in shapes) edge(linkId(i), l.from, l.to) }
    flow.steps.filter { it.onError != null && it.onError in shapes }.forEach { edge(errorLinkId(it.id), errorId(it.id), it.onError!!) }
    line("    </bpmndi:BPMNPlane>")
    line("  </bpmndi:BPMNDiagram>")
    line("</bpmn:definitions>")
    return sb.toString()
}

private fun n(d: Double): String = if (d == Math.rint(d)) d.toLong().toString() else "%.1f".format(java.util.Locale.ROOT, d)

private fun esc(s: String): String = buildString {
    for (c in s) when (c) {
        '&' -> append("&amp;"); '<' -> append("&lt;"); '>' -> append("&gt;"); '"' -> append("&quot;")
        '\n' -> append("&#10;"); '\r' -> append("&#13;"); '\t' -> append("&#9;")
        else -> append(c)
    }
}

/** What each supported element may hold besides these. */
private val ALWAYS_OK = setOf("documentation", "extensionElements", "incoming", "outgoing")
private val STEP_ELEMENTS = setOf("task", "serviceTask", "userTask", "exclusiveGateway", "parallelGateway", "endEvent", "intermediateCatchEvent")

/** A flow from BPMN 2.0 XML: the subset [toBpmn] writes, as Camunda Modeler and bpmn.io save it. Anything else is refused by name. */
fun fromBpmn(xml: String): Imported {
    val doc = try {
        val f = DocumentBuilderFactory.newInstance()
        f.isNamespaceAware = true
        // No DTDs, no external entities (XXE).
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        f.setFeature("http://xml.org/sax/features/external-general-entities", false)
        f.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        f.isXIncludeAware = false
        f.isExpandEntityReferences = false
        f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
        f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        f.newDocumentBuilder().apply { setErrorHandler(null) }.parse(InputSource(StringReader(xml)))
    } catch (e: Exception) {
        return Imported.Refused(listOf("not a readable BPMN file (${(e.message ?: "").lineSequence().first().take(120)})"))
    }
    val root = doc.documentElement
    if (root.namespaceURI != BPMN_NS || root.localName != "definitions") return Imported.Refused(listOf("not a BPMN file"))

    val unsupported = LinkedHashSet<String>()
    fun Element.kids() = (0 until childNodes.length).map { childNodes.item(it) }.filterIsInstance<Element>().filter { it.namespaceURI == BPMN_NS }
    val processes = root.kids().filter { it.localName == "process" }
    root.kids().filter { it.localName !in setOf("process", "error") }.forEach { unsupported += it.localName }
    if (processes.size > 1) unsupported += "process (more than one)"
    val process = processes.firstOrNull() ?: return Imported.Refused(unsupported.toList().ifEmpty { listOf("no process") })

    /** Flags every child of [e] that isn't in [allowed]. */
    fun only(e: Element, allowed: Set<String>) = e.kids().filter { it.localName !in ALWAYS_OK + allowed }.forEach { unsupported += it.localName }
    val nodes = process.kids().filter { it.localName !in ALWAYS_OK }
    for (e in nodes) when (e.localName) {
        "startEvent" -> only(e, setOf("timerEventDefinition", "conditionalEventDefinition"))
        "intermediateCatchEvent" -> only(e, setOf("timerEventDefinition"))
        "boundaryEvent" -> only(e, setOf("errorEventDefinition"))
        "sequenceFlow" -> only(e, setOf("conditionExpression"))
        in STEP_ELEMENTS -> only(e, emptySet())
        else -> unsupported += e.localName
    }
    if (nodes.count { it.localName == "startEvent" } > 1) unsupported += "startEvent (more than one)"
    if (unsupported.isNotEmpty()) return Imported.Refused(unsupported.toList())

    fun Element.sophi(name: String): String? = getAttributeNS(SOPHI_NS, name).takeIf { hasAttributeNS(SOPHI_NS, name) }
    fun Element.attr(name: String): String? = getAttribute(name).takeIf { hasAttribute(name) }
    fun Element.child(name: String): Element? = kids().firstOrNull { it.localName == name }
    fun Element.text(): String = textContent.trim()
    val idOf = HashMap<String, String>()
    fun stepId(xmlId: String) = idOf.getOrPut(xmlId) { xmlId.replace(Regex("[^A-Za-z0-9_-]"), "_").take(40) }

    val startEl = nodes.firstOrNull { it.localName == "startEvent" }
    val start = when {
        startEl?.child("timerEventDefinition") != null -> Start("timer", cron = startEl.child("timerEventDefinition")!!.child("timeCycle")?.text())
        startEl?.child("conditionalEventDefinition") != null -> Start("watch", url = startEl.sophi("url"))
        else -> Start("manual")
    }
    val boundaries = nodes.filter { it.localName == "boundaryEvent" }
    val flows = nodes.filter { it.localName == "sequenceFlow" }
    val onError = boundaries.mapNotNull { b ->
        val target = flows.firstOrNull { it.attr("sourceRef") == b.attr("id") }?.attr("targetRef") ?: return@mapNotNull null
        (b.attr("attachedToRef") ?: return@mapNotNull null) to target
    }.toMap()
    val defaults = nodes.mapNotNull { it.attr("default") }.toSet()
    val json = Json { ignoreUnknownKeys = true }

    val steps = nodes.filter { it.localName in STEP_ELEMENTS }.map { e ->
        val xmlId = e.attr("id") ?: ""
        val label = (e.attr("name")?.takeIf { it.isNotBlank() } ?: xmlId).take(200)
        val base = Step(stepId(xmlId), "", label, retries = e.sophi("retries")?.toIntOrNull() ?: 0, onError = onError[xmlId]?.let(::stepId))
        when (e.localName) {
            "task" -> base.copy(type = "agent", goal = e.sophi("goal") ?: label,
                deny = e.sophi("deny")?.let { d -> runCatching { json.decodeFromString(ListSerializer(Deny.serializer()), d) }.getOrNull() })
            "serviceTask" -> base.copy(type = "tool", tool = e.sophi("tool"),
                args = e.sophi("args")?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() })
            "userTask" -> base.copy(type = "user", question = e.sophi("question") ?: label,
                choices = e.sophi("choices")?.let { c -> runCatching { json.parseToJsonElement(c).jsonArray.map { (it as JsonPrimitive).content } }.getOrNull() })
            "exclusiveGateway" -> base.copy(type = "exclusive")
            "parallelGateway" -> base.copy(type = "parallel")
            "intermediateCatchEvent" -> {
                val timer = e.child("timerEventDefinition")
                val minutes = timer?.child("timeDuration")?.text()?.let { d -> runCatching { Duration.parse(d) }.getOrNull() }
                    ?.takeIf { it.toSeconds() % 60 == 0L }?.toMinutes()?.toInt()
                base.copy(type = "wait", waitMinutes = minutes, until = if (minutes == null) timer?.child("timeDate")?.text() else null)
            }
            else -> base.copy(type = "end")
        }
    }
    val hidden = setOfNotNull(startEl?.attr("id")) + boundaries.mapNotNull { it.attr("id") }
    val links = flows.filter { it.attr("sourceRef") !in hidden }.map { f ->
        Link(stepId(f.attr("sourceRef") ?: ""), stepId(f.attr("targetRef") ?: ""),
            condition = f.child("conditionExpression")?.text()?.takeIf { it.isNotEmpty() },
            ask = f.sophi("ask"), default = f.attr("id") in defaults)
    }
    val name = process.attr("name")?.takeIf { it.isNotBlank() } ?: "Imported flow"
    return Imported.Ok(Flow(name, start, steps, links))
}
