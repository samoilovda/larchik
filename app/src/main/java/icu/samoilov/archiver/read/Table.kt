package icu.samoilov.archiver.read

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.take
import java.io.Closeable
import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import kotlin.math.floor
import kotlin.math.roundToLong

private const val columns = 16384
private const val rowsLimit = 1048576
private val literals = Regex(""""[^"]*"|\\.|\[[^]]*]""")

private val elapsed = Regex("""\[(h+|m+|s+)]""")
private val money = Regex("""\[\$([^\]-]+)""")
private const val MONEY = "money "

private fun dateFormat(id: Int, code: String): String {
    // Hours that go on past a day.
    if (id == 46 || elapsed.containsMatchIn(code.lowercase())) return "elapsed"
    val pattern = literals.replace(code.lowercase().substringBefore(';'), "")
    val date = id in 14..17 || id == 22 || id in 27..36 || id in 50..58 || pattern.any { it in "yd" }
    val time = id in 18..22 || id in 45..47 || pattern.any { it in "hs" }
    return when {
        date && time -> "datetime"
        date || !time && 'm' in pattern -> "date"
        time -> "time"
        else -> money.find(code)?.let { MONEY + it.groupValues[1].trim() } ?: literals.replace(code, "").firstOrNull { it in "$€£₽¥" }?.let { "$MONEY$it" }.orEmpty()
    }
}

private fun serial(value: String, format: String, mac: Boolean): String {
    if (format == "") return value
    if (format.startsWith(MONEY)) return if (value.isEmpty()) value else value + " " + format.removePrefix(MONEY)
    if (format == "elapsed") {
        val seconds = value.toDoubleOrNull()?.takeIf { it in -1_000_000.0..3_000_000.0 }?.let { (it * 86400).roundToLong() } ?: return value
        val all = kotlin.math.abs(seconds)
        return (if (seconds < 0) "-" else "") + "%d:%02d".format(all / 3600, all / 60 % 60) + if (all % 60 > 0) ":%02d".format(all % 60) else ""
    }
    val d = value.toDoubleOrNull()?.takeIf { it in -1_000_000.0..3_000_000.0 } ?: return value
    val days = floor(d).toLong()
    val time = LocalTime.ofSecondOfDay(((d - days) * 86400).roundToLong() % 86400)
    if (format == "time") return time.toString()
    val date = when {
        mac -> LocalDate.of(1904, 1, 1).plusDays(days).toString()
        days == 60L -> "1900-02-29"
        else -> LocalDate.of(1899, 12, 31).plusDays(if (days > 60) days - 1 else days).toString()
    }
    return if (format == "date") date else "$date $time"
}

private fun Node.rich() = all("t").joinToString("") { it.text() }

private fun Node.excel(strings: List<String>, formats: List<String>, mac: Boolean): List<String> {
    val row = ArrayList<String>()
    for (cell in children) {
        checkRead()
        if (cell.name != "c") continue
        var col = 0
        for (ch in cell["r"].uppercase()) {
            if (ch !in 'A'..'Z') break
            col = col * 26 + (ch - 'A') + 1
            if (col > columns) tooLarge()
        }
        if (row.size >= columns) tooLarge()
        while (row.size < col - 1) row.add("")
        val value = cell.child("v")?.text().orEmpty()
        row.add(when (cell["t"]) {
            "s" -> strings.getOrNull(value.toIntOrNull() ?: -1) ?: broken()
            "inlineStr" -> cell.rich()
            "b" -> if (value == "1" || value == "true") "TRUE" else "FALSE"
            "", "n" -> serial(value, formats.getOrNull(cell["s"].toIntOrNull() ?: 0).orEmpty(), mac)
            else -> value
        })
    }
    return row
}

private fun Node.repeatCount(key: String, max: Int) = this[key].ifEmpty { "1" }.toIntOrNull()
    ?.takeIf { it in 1..max } ?: tooLarge()

private fun Node.calc(): List<String> {
    val row = ArrayList<String>()
    var gap = 0
    for (cell in children) {
        checkRead()
        if (cell.name !in setOf("table-cell","covered-table-cell")) continue
        val repeat = cell.repeatCount("number-columns-repeated", columns)
        if (gap + row.size + repeat > columns) tooLarge()
        val text = cell.all("p").joinToString("\n") { it.text() }
        val value = when (cell["value-type"]) {
            "date" -> cell["date-value"]
            "time" -> cell["time-value"]
            "boolean" -> cell["boolean-value"].uppercase()
            "string" -> cell["string-value"]
            "error" -> text
            "currency" -> cell["value"].let { if (it.isEmpty() || cell["currency"].isEmpty()) it else it + " " + cell["currency"] }
            else -> cell["value"]
        }.ifEmpty { text }
        if (value.isEmpty()) gap += repeat else {
            repeat(gap) { row.add("") }
            gap = 0
            repeat(repeat) { row.add(value) }
        }
    }
    return row
}

class Table internal constructor(private val store: Store, val sheets: List<String>,
    private val paths: List<String>, private val strings: List<String>, private val formats: List<String>,
    private val mac: Boolean) : Closeable {
    override fun close() = store.close()

    /** Zero-based sheet index. Collecting again opens a fresh stream. */
    fun rows(sheet: Int): Flow<List<String>> = flow {
        if (sheet !in sheets.indices) broken()
        val ods = paths.isEmpty()
        val context = currentCoroutineContext()
        store.input(if (ods) "content.xml" else paths[sheet]).use {
            val xml = Markup(it.characters(), active = { context.ensureActive() })
            var current = -1
            var count = 0
            var blanks = 0
            while (xml.next()) {
                context.ensureActive()
                val n = xml.node
                if (ods && n.name == "table") {
                    if (xml.end && current == sheet) break
                    if (!xml.end) current++
                }
                if (xml.end || (if (ods) current != sheet || n.name != "table-row" else n.name != "row")) continue
                val times = if (ods) n.repeatCount("number-rows-repeated", rowsLimit) else 1
                val row = if (ods) xml.tree().calc() else xml.tree().excel(strings, formats, mac)
                val index = if (ods) count + 1 else n["r"].toIntOrNull() ?: (count + 1)
                if (index !in 1..rowsLimit || times + maxOf(index - 1, count) > rowsLimit) tooLarge()
                blanks += maxOf(0, index - 1 - count)
                count = maxOf(count, index - 1) + times
                // Calc pads sheets with long runs of empty cells and rows.
                if (row.isEmpty()) blanks += times else {
                    repeat(blanks) { emit(emptyList()) }
                    blanks = 0
                    repeat(times) { emit(row) }
                }
            }
        }
    }.catch { if (it is Exception) failure(it) else throw it }.flowOn(Dispatchers.IO)

    suspend fun widths(sheet: Int, sample: Int = 64): List<Int> {
        val widths = mutableListOf<Int>()
        rows(sheet).take(sample).collect { row ->
            while (widths.size < row.size) widths.add(0)
            row.forEachIndexed { i, text -> widths[i] = maxOf(widths[i], text.length) }
        }
        return widths
    }
}

suspend fun openTable(source: File): Table = open(source) { store ->
    if (source.extension.equals("xls", true)) throw ReadError(Reason.XLS)
    if (!isTable(source.name)) throw ReadError(Reason.UNKNOWN)
    store.unzip()
    val sheets = mutableListOf<String>()
    val paths = mutableListOf<String>()
    val strings = mutableListOf<String>()
    val formats = mutableListOf<String>()
    var mac = false
    if (source.extension.equals("ods", true)) {
        store.input("content.xml").use {
            val xml = Markup(it.characters())
            while (xml.next()) if (!xml.end && xml.node.name == "table") sheets.add(xml.node["name"])
        }
    } else {
        val path = "xl/workbook.xml"
        val workbook = store.xml(path)
        mac = workbook.first("workbookpr")?.get("date1904") in setOf("1","true")
        val rels = store.relationships(path)
        for (sheet in workbook.all("sheet")) {
            sheets.add(sheet["name"])
            paths.add(rels[sheet["id"]] ?: "xl/worksheets/sheet" + sheets.size + ".xml")
            if (paths.last() !in store.names) broken()
        }
        val styles = store.optional("xl/styles.xml")
        val codes = styles.all("numfmt").associate { it["numfmtid"] to it["formatcode"] }
        styles.first("cellxfs")?.all("xf")?.forEach {
            val id = it["numfmtid"]
            formats.add(dateFormat(id.toIntOrNull() ?: 0, codes[id].orEmpty()))
        }
        if ("xl/sharedStrings.xml" in store.names) store.input("xl/sharedStrings.xml").use {
            val xml = Markup(it.characters())
            while (xml.next()) if (!xml.end && xml.node.name == "si") strings.add(xml.tree().rich())
        }
    }
    if (sheets.isEmpty()) broken()
    Table(store, sheets, paths, strings, formats, mac)
}
