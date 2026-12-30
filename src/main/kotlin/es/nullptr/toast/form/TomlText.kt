package es.nullptr.toast.form

import com.intellij.openapi.editor.Document
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.util.PsiTreeUtil
import es.nullptr.toast.project.FlatToml
import org.toml.lang.TomlLanguage
import org.toml.lang.psi.TomlArray
import org.toml.lang.psi.TomlArrayTable
import org.toml.lang.psi.TomlInlineTable
import org.toml.lang.psi.TomlKey
import org.toml.lang.psi.TomlKeyValue
import org.toml.lang.psi.TomlLiteral
import org.toml.lang.psi.TomlTable
import org.toml.lang.psi.TomlValue
import org.toml.lang.psi.ext.TomlLiteralKind
import org.toml.lang.psi.ext.kind
import java.math.BigDecimal

data class TextEdit(val range: TextRange, val text: String)

data class OtherValue(val text: String)

class TomlText private constructor(private val text: String, root: List<TomlKeyValue>, private val tables: List<Table>, val arrays: List<TomlArrayTable>, val error: Problem?) {
	data class Problem(val message: String, val offset: Int)

	private class Table(val path: List<String>, val header: TomlTable?, val inline: TomlInlineTable?, val entries: List<TomlKeyValue>)

	private class Entry(val path: List<String>, val element: TomlKeyValue, val table: Table)

	private val top = Table(emptyList(), null, null, root)
	private val entries = (listOf(top) + tables).flatMap(::flatten)

	private fun flatten(table: Table): List<Entry> = table.entries.flatMap { element ->
		val path = table.path + names(element.key)
		val inline = element.value as? TomlInlineTable
		listOf(Entry(path, element, table)) + if (inline == null) emptyList() else flatten(Table(path, null, inline, inline.entries))
	}

	private fun entry(path: List<String>) = entries.firstOrNull { it.path == path }

	operator fun get(path: List<String>): Any? = entry(path)?.let { decode(it.element.value) }

	private fun isTall(array: TomlArray) = array.text.contains('\n')

	fun set(path: List<String>, value: String): List<TextEdit> {
		val found = entry(path)
		if (found != null) return listOf(TextEdit((found.element.value ?: return emptyList()).textRange, value))
		if (tables.any { it.path.size >= path.size && it.path.take(path.size) == path }) return emptyList()
		val parent = path.dropLast(1)
		tables.lastOrNull { it.path == parent }?.let { return listOf(append(it, listOf(path.last()), value)) }
		if (parent.isEmpty()) return listOf(append(top, path, value))
		for (size in parent.size downTo 1) {
			val start = parent.take(size)
			entry(start)?.let { return (it.element.value as? TomlInlineTable)?.let { inline -> listOf(append(inline, path.drop(size), value)) } ?: emptyList() }
			val sibling = entries.lastOrNull { it.table.inline == null && it.table.path.size < size && it.path.size > size && it.path.take(size) == start } ?: continue
			return listOf(after(sibling.element, path.drop(sibling.table.path.size), value))
		}
		return listOf(TextEdit(TextRange(text.length, text.length), (if (text.isBlank()) "" else if (text.endsWith('\n')) "\n" else "\n\n") + "[${key(parent)}]\n${key(path.takeLast(1))} = $value\n"))
	}

	private fun append(table: Table, path: List<String>, value: String): TextEdit {
		table.entries.lastOrNull()?.let { return after(it, path, value) }
		val line = "${key(path)} = $value\n"
		if (table.header != null) return insertLine(lineEnd(table.header.header.textRange.endOffset), line)
		val first = (tables.mapNotNull { it.header } + arrays).minOfOrNull { it.textRange.startOffset } ?: return insertLine(text.length, line)
		var at = lineStart(first)
		while (at > 0 && text.substring(lineStart(at - 1), at).trimStart().startsWith("#")) at = lineStart(at - 1)
		return TextEdit(TextRange(at, at), line + "\n")
	}

	private fun after(sibling: TomlKeyValue, path: List<String>, value: String): TextEdit {
		val start = sibling.textRange.startOffset
		val indent = text.substring(lineStart(start), start).takeIf { it.isBlank() }.orEmpty()
		return insertLine(lineEnd(sibling.textRange.endOffset), "$indent${key(path)} = $value\n")
	}

	private fun append(table: TomlInlineTable, path: List<String>, value: String): TextEdit {
		val last = table.entries.lastOrNull()
		val at = last?.textRange?.endOffset ?: (table.textRange.startOffset + 1)
		return TextEdit(TextRange(at, at), if (last == null) " ${key(path)} = $value " else ", ${key(path)} = $value")
	}

	private fun insertLine(at: Int, line: String) = TextEdit(TextRange(at, at), if (at > 0 && text[at - 1] != '\n') "\n$line" else line)

	fun remove(path: List<String>): List<TextEdit> {
		val entry = entry(path) ?: return emptyList()
		val range = entry.element.textRange
		if (entry.table.inline != null) {
			val siblings = entry.table.entries
			if (siblings.size == 1) return if (entry.table.path.size < path.size && entry(entry.table.path) != null) remove(entry.table.path) else emptyList()
			val i = siblings.indexOf(entry.element)
			return listOf(TextEdit(if (i == 0) TextRange(range.startOffset, siblings[1].textRange.startOffset) else TextRange(siblings[i - 1].textRange.endOffset, range.endOffset), ""))
		}
		val line = TextRange(lineStart(range.startOffset), lineEnd(range.endOffset))
		val header = entry.table.header?.header
		if (header != null && entry.table.entries.size == 1) {
			val end = (tables.mapNotNull { it.header } + arrays).map { it.textRange.startOffset }.filter { it > range.endOffset }.minOrNull()?.let(::lineStart) ?: text.length
			val from = lineEnd(header.textRange.endOffset)
			if (text.substring(from, line.startOffset).isBlank() && text.substring(line.endOffset, end).isBlank() && !text.substring(header.textRange.endOffset, from).contains('#')) {
				var start = lineStart(header.textRange.startOffset)
				while (start > 0 && text.substring(lineStart(start - 1), start).isBlank()) start = lineStart(start - 1)
				val stop = if (end == text.length) end else line.endOffset
				return listOf(TextEdit(TextRange(start, stop), ""))
			}
		}
		return listOf(TextEdit(line, ""))
	}

	fun setList(path: List<String>, items: List<Any>, tall: Boolean = false, read: (Any?) -> Any? = { it }, encode: (Any) -> String): List<TextEdit> {
		val array = entry(path)?.element?.value as? TomlArray
		if (array == null || array.elements.isEmpty() || items.isEmpty() || PsiTreeUtil.findChildOfType(array, PsiErrorElement::class.java) != null) {
			return set(path, if (items.isEmpty()) "[]" else if (tall) items.joinToString("", "[", "\n]") { "\n\t${encode(it)}," } else items.joinToString(", ", "[", "]") { encode(it) })
		}
		val old = array.elements
		val was = old.map { read(decode(it)) }
		var start = 0
		while (start < minOf(was.size, items.size) && was[start] == items[start]) start++
		var end = 0
		while (end < minOf(was.size, items.size) - start && was[was.size - 1 - end] == items[items.size - 1 - end]) end++
		val gone = old.subList(start, old.size - end)
		val new = items.subList(start, items.size - end)
		val edits = ArrayList<TextEdit>()
		for (i in 0 until minOf(gone.size, new.size)) if (was[start + i] != new[i]) edits += TextEdit(gone[i].textRange, encode(new[i]))
		if (gone.size > new.size) edits += removeItems(array, start + new.size, start + gone.size)
		if (new.size > gone.size) edits += insertItems(array, start + gone.size, new.drop(gone.size).map(encode))
		return edits
	}

	fun tables(path: List<String>): List<TomlArrayTable> = arrays.filter { names(it.header.key) == path }

	fun inTable(table: TomlArrayTable, key: String): Any? = entryIn(table, key)?.let { decode(it.value) }

	private fun entryIn(table: TomlArrayTable, key: String) = table.entries.firstOrNull { names(it.key) == listOf(key) }

	fun setInTable(table: TomlArrayTable, key: String, value: String): TextEdit {
		entryIn(table, key)?.value?.let { return TextEdit(it.textRange, value) }
		return table.entries.lastOrNull()?.let { after(it, listOf(key), value) } ?: insertLine(lineEnd(table.header.textRange.endOffset), "$key = $value\n")
	}

	fun addTable(path: List<String>, values: List<Pair<String, String>>): List<TextEdit> {
		val block = "[[${key(path)}]]\n" + values.joinToString("") { (name, value) -> "$name = $value\n" }
		val last = tables(path).lastOrNull()?.let(::block)
		val at = last?.endOffset ?: text.length
		val before = text.substring(0, at)
		return listOf(TextEdit(TextRange(at, at), (if (before.isBlank()) "" else if (before.endsWith("\n")) "\n" else "\n\n") + block))
	}

	private fun block(table: TomlArrayTable) = TextRange(lineStart(table.textRange.startOffset), lineEnd(table.entries.lastOrNull()?.textRange?.endOffset ?: table.header.textRange.endOffset))

	fun removeTable(table: TomlArrayTable): List<TextEdit> {
		val block = block(table)
		var start = block.startOffset
		while (start > 0 && text.substring(lineStart(start - 1), start).isBlank()) start = lineStart(start - 1)
		var end = block.endOffset
		if (start == 0) while (end < text.length && text.substring(end, lineEnd(end)).isBlank()) end = lineEnd(end)
		return listOf(TextEdit(TextRange(start, end), ""))
	}

	fun swapTables(a: TomlArrayTable, b: TomlArrayTable): List<TextEdit> {
		val (one, two) = block(a) to block(b)
		fun lines(range: TextRange) = range.substring(text).let { if (it.endsWith('\n')) it else "$it\n" }
		return listOf(TextEdit(one, lines(two)), TextEdit(two, lines(one)))
	}

	private fun afterComma(item: TomlValue): Int {
		var at = item.textRange.endOffset
		while (at < text.length && text[at] in " \t") at++
		return if (at < text.length && text[at] == ',') at + 1 else item.textRange.endOffset
	}

	private fun removeItems(array: TomlArray, from: Int, to: Int): TextEdit {
		val items = array.elements
		val first = items[from].textRange.startOffset
		val end = afterComma(items[to - 1])
		if (isTall(array) && text.substring(lineStart(first), first).isBlank()) {
			val rest = text.substring(end, lineEnd(end))
			if (rest.isBlank() || rest.trimStart().startsWith("#")) return TextEdit(TextRange(lineStart(first), lineEnd(end)), "")
		}
		if (to < items.size) return TextEdit(TextRange(first, items[to].textRange.startOffset), "")
		return TextEdit(TextRange(if (from > 0) items[from - 1].textRange.endOffset else first, items[to - 1].textRange.endOffset), "")
	}

	private fun insertItems(array: TomlArray, at: Int, new: List<String>): List<TextEdit> {
		val items = array.elements
		if (at == 0) {
			val start = items[0].textRange.startOffset
			val indent = text.substring(lineStart(start), start)
			return listOf(TextEdit(TextRange(start, start), new.joinToString("") { if (isTall(array) && indent.isBlank()) "$it,\n$indent" else "$it, " }))
		}
		val before = items[at - 1]
		val end = before.textRange.endOffset
		val comma = afterComma(before)
		val start = before.textRange.startOffset
		val indent = text.substring(lineStart(start), start)
		if (!isTall(array) || !indent.isBlank()) return listOf(TextEdit(TextRange(end, end), new.joinToString("") { ", $it" }))
		val line = lineEnd(comma)
		val lines = new.joinToString("") { "$indent$it,\n" }
		return (if (comma == end) listOf(TextEdit(TextRange(end, end), ",")) else emptyList()) + TextEdit(TextRange(line, line), lines)
	}

	private fun lineStart(offset: Int) = text.lastIndexOf('\n', offset - 1) + 1
	private fun lineEnd(offset: Int) = text.indexOf('\n', offset).let { if (it < 0) text.length else it + 1 }

	fun isLiteral(path: List<String>): Boolean? = (entry(path)?.element?.value as? TomlLiteral)?.takeIf { it.kind is TomlLiteralKind.String }?.text?.startsWith("'")

	companion object {
		private val BARE = Regex("[A-Za-z0-9_-]+")

		fun parse(project: Project, text: String): TomlText {
			val file = PsiFileFactory.getInstance(project).createFileFromText("form.toml", TomlLanguage, text, false, true)
			val arrays = file.children.filterIsInstance<TomlArrayTable>()
			val inArrays = arrays.map { names(it.header.key) }
			val tables = file.children.filterIsInstance<TomlTable>().map { Table(names(it.header.key), it, null, it.entries) }.filter { table -> inArrays.none { it.isNotEmpty() && table.path.take(it.size) == it } }
			val broken = PsiTreeUtil.findChildOfType(file, PsiErrorElement::class.java)
			val problem = broken?.let { Problem("line ${StringUtil.offsetToLineNumber(text, it.textRange.startOffset) + 1}: ${it.errorDescription}", it.textRange.startOffset) }
			return TomlText(text, file.children.filterIsInstance<TomlKeyValue>(), tables, arrays, problem)
		}

		fun names(key: TomlKey?): List<String> = key?.segments?.map { it.name ?: it.text }.orEmpty()

		fun decode(value: TomlValue?): Any? = when (value) {
			null -> null
			is TomlArray -> value.elements.map { decode(it) }
			is TomlLiteral -> when (val kind = value.kind) {
				is TomlLiteralKind.String -> kind.value ?: OtherValue(value.text)
				is TomlLiteralKind.Boolean -> value.text == "true"
				is TomlLiteralKind.Number -> number(value.text) ?: OtherValue(value.text)
				else -> OtherValue(value.text)
			}
			else -> OtherValue(value.text)
		}

		private fun number(text: String): Any? {
			val plain = text.replace("_", "").removePrefix("+")
			val radix = mapOf("0x" to 16, "0o" to 8, "0b" to 2).entries.firstOrNull { plain.startsWith(it.key) }
			if (radix != null) return plain.drop(2).toLongOrNull(radix.value)
			return plain.toLongOrNull() ?: plain.takeUnless { it.endsWith("inf") || it.endsWith("nan") }?.toDoubleOrNull()
		}

		private fun key(path: List<String>) = path.joinToString(".") { if (BARE.matches(it)) it else FlatToml.quote(it) }

		fun quote(value: String, literal: Boolean): String = if (literal && value.none { it == '\'' || it < ' ' }) "'$value'" else FlatToml.quote(value)

		fun float(value: Double): String = BigDecimal(value.toString()).stripTrailingZeros().toPlainString().let { if ('.' in it) it else "$it.0" }

		fun apply(document: Document, edits: List<TextEdit>) {
			for (edit in edits.sortedByDescending { it.range.startOffset }) document.replaceString(edit.range.startOffset, edit.range.endOffset, edit.text)
		}

		fun apply(text: String, edits: List<TextEdit>): String = edits.sortedByDescending { it.range.startOffset }.fold(text) { all, edit -> edit.range.replace(all, edit.text) }
	}
}
