package es.nullptr.toast.cpp

import com.intellij.openapi.util.TextRange

object CppEdits {
	fun unit(text: CharSequence): String {
		val first = Regex("^([ \\t]+)[^\\s*]", RegexOption.MULTILINE).findAll(text).map { it.groupValues[1] }.firstOrNull { it.startsWith('\t') || it.length > 1 } ?: return "\t"
		return if (first.startsWith('\t')) "\t" else " ".repeat(if (first.length % 4 == 0) 4 else 2)
	}

	fun lineStart(text: CharSequence, offset: Int): Int = text.lastIndexOf('\n', offset - 1) + 1
	fun lineEnd(text: CharSequence, offset: Int): Int = text.indexOf('\n', offset).let { if (it < 0) text.length else it }
	fun indentAt(text: CharSequence, offset: Int): String = text.subSequence(lineStart(text, offset), text.length).takeWhile { it == ' ' || it == '\t' }.toString()

	private fun indented(code: String, indent: String) = code.lines().joinToString("\n") { if (it.isEmpty()) it else indent + it }

	fun signature(returnType: String, name: String, parameters: List<CppParameter>, isConst: Boolean = false, withDefaults: Boolean = false): String {
		val list = parameters.joinToString { "${it.type} ${it.name}".trim() + if (withDefaults && it.default != null) " = ${it.default}" else "" }
		val const = if (isConst) " const" else ""
		return if (returnType == "void" || returnType.isEmpty()) "void $name($list)$const" else "auto $name($list)$const -> $returnType"
	}

	fun member(file: CppFile, type: CppType, access: Access, code: String, isApart: Boolean = false, next: CppMember? = null): Edit {
		val text = file.text
		val outer = indentAt(text, type.range.startOffset)
		val indent = type.members.firstOrNull { text.subSequence(lineStart(text, it.range.startOffset), it.range.startOffset).isBlank() && lineStart(text, it.range.startOffset) > type.body.startOffset }?.let { indentAt(text, it.range.startOffset) } ?: (outer + unit(text))
		val written = indented(code, indent)
		val section = type.sections.lastOrNull { it.access == access && (it.isWritten || type.members.any { member -> it.range.contains(member.range) }) }
		val previous = next ?: section?.let { type.members.lastOrNull { member -> it.range.contains(member.range) } }
		if (previous != null) {
			val end = lineEnd(text, previous.range.endOffset)
			if (end >= type.body.endOffset) return Edit(previous.range.endOffset, "\n$written\n$outer")
			return Edit(end, (if (isApart) "\n\n" else "\n") + written)
		}
		if (section != null && section.isWritten) return Edit(section.range.startOffset, "\n$written" + if (lineEnd(text, section.range.startOffset) >= type.body.endOffset) "\n$outer" else "")
		val isDefault = access == type.sections.first().access && type.sections.size == 1 && type.members.isEmpty()
		val label = if (isDefault) "" else "$outer${access.name.lowercase()}:\n"
		val close = if (type.isClosed) type.body.endOffset - 1 else type.body.endOffset
		val last = (close downTo type.body.startOffset + 1).first { it == type.body.startOffset + 1 || !text[it - 1].isWhitespace() }
		val gap = if (type.members.isEmpty()) "\n" else "\n\n"
		return Edit(TextRange(last, close), "$gap$label$written\n$outer")
	}

	fun include(file: CppFile, path: String, isQuoted: Boolean = false): Edit? {
		if (file.includes.any { it.path == path }) return null
		val line = if (isQuoted) "#include \"$path\"" else "#include <$path>"
		val same = file.includes.filter { it.isQuoted == isQuoted }
		same.firstOrNull { it.path > path }?.takeIf { !isQuoted }?.let { return Edit(it.range.startOffset, "$line\n") }
		same.lastOrNull()?.let { return Edit(lineEnd(file.text, it.range.endOffset), "\n$line") }
		file.includes.lastOrNull()?.let { return Edit(lineEnd(file.text, it.range.endOffset), "\n\n$line") }
		Regex("^[ \\t]*#[ \\t]*pragma[ \\t]+once[^\\n]*", RegexOption.MULTILINE).find(file.text)?.let { return Edit(it.range.last + 1, "\n\n$line") }
		return Edit(0, "$line\n\n")
	}

	fun definitions(source: CppFile, type: CppType): List<CppDefinition> = source.definitions.filter { isOf(it, type.fullName) }

	fun isOf(definition: CppDefinition, type: String): Boolean {
		val full = listOfNotNull(definition.namespace?.fullName?.ifEmpty { null }, definition.owner).joinToString("::")
		return full == type || type.endsWith("::$full") || definition.owner == type
	}

	fun definition(source: CppFile, type: CppType, code: (owner: String) -> String): Edit {
		definitions(source, type).lastOrNull()?.let { return Edit(it.range.endOffset, "\n\n" + code(it.owner)) }
		val space = type.namespace?.fullName.orEmpty()
		val short = type.fullName.removePrefix("$space::")
		val block = source.namespaces.lastOrNull { it.fullName == space && space.isNotEmpty() }
		if (block != null) {
			val close = block.body.endOffset - 1
			var at = close
			while (source.text[at - 1].isWhitespace()) at--
			return Edit(at, "\n\n" + code(short) + if (source.text.subSequence(at, close).contains('\n')) "" else "\n\n")
		}
		val text = source.text
		val end = text.trimEnd().length
		return Edit(TextRange(end, text.length), (if (end == 0) "" else "\n\n") + code(if (space.isEmpty()) short else type.fullName) + "\n")
	}

	fun statement(text: CharSequence, code: CharSequence, body: TextRange, lines: String): Edit {
		val outer = indentAt(text, body.startOffset)
		val inner = outer + unit(text)
		val close = body.endOffset - 1
		val inside = code.subSequence(body.startOffset + 1, close)
		val written = indented(lines, inner)
		Regex("(?:^|(?<=[;}\\n]))[ \\t]*return\\b[^;{}]*;\\s*$").find(inside)?.let { match ->
			val at = body.startOffset + 1 + match.range.first
			if (lineStart(text, at + match.value.indexOf("return")) >= body.startOffset) return Edit(lineStart(text, at + match.value.indexOf("return")), "$written\n")
		}
		var at = close
		while (at > body.startOffset + 1 && text[at - 1].isWhitespace()) at--
		return Edit(TextRange(at, close), "\n$written\n$outer")
	}
}

class NodeEditor(private val changes: Changes, private val node: NodeClass) {
	private val name = node.type.fullName

	private fun inClass(how: (CppFile, CppType) -> Edit?) = changes.edit(node.header) { text -> CppFile.parse(text).let { file -> file.type(name)?.let { how(file, it) } } }

	fun member(access: Access, code: String, isApart: Boolean = false, after: String? = null) =
		inClass { file, type -> CppEdits.member(file, type, access, code, isApart, after?.let { type.members.firstOrNull { member -> member.name == it } }) }

	fun beforeClass(code: String) = inClass { file, type ->
		var at = CppEdits.lineStart(file.text, type.range.startOffset)
		while (at > 0) {
			val above = CppEdits.lineStart(file.text, at - 1)
			val line = file.text.substring(above, at - 1).trim()
			if (line.isEmpty() || !(line.startsWith("//") || line.startsWith("*") || line.startsWith("/*") || line.endsWith("*/"))) break
			at = above
		}
		val indent = CppEdits.indentAt(file.text, type.range.startOffset)
		Edit(at, code.lines().joinToString("\n") { if (it.isEmpty()) it else indent + it } + "\n\n")
	}

	fun include(path: String) = changes.edit(node.header) { text -> CppEdits.include(CppFile.parse(text), path) }
	fun includeInSource(path: String) = changes.edit(node.source ?: node.header) { text -> CppEdits.include(CppFile.parse(text), path) }

	fun function(access: Access, name: String, returnType: String, parameters: List<CppParameter>, body: String, attributes: String = "", isConst: Boolean = false, isApart: Boolean = false) {
		val declaration = (if (attributes.isEmpty()) "" else "$attributes\n") + CppEdits.signature(returnType, name, parameters, isConst, true)
		if (node.source == null) return member(access, "$declaration ${block(changes.text(node.header), body)}", isApart || attributes.isNotEmpty())
		member(access, "$declaration;", isApart || attributes.isNotEmpty())
		define(name, returnType, parameters, body, isConst)
	}

	private fun define(name: String, returnType: String, parameters: List<CppParameter>, body: String, isConst: Boolean = false) = changes.edit(node.source!!) { text ->
		CppEdits.definition(CppFile.parse(text), node.type) { owner -> "${CppEdits.signature(returnType, "$owner::$name", parameters, isConst)} ${block(text, body)}" }
	}

	private fun block(text: String, body: String): String {
		val unit = CppEdits.unit(text)
		return if (body.isEmpty()) "{ }" else "{\n" + body.lines().joinToString("\n") { if (it.isEmpty()) it else unit + it } + "\n}"
	}

	fun addTo(function: String, lines: String) {
		val inline = CppFile.parse(changes.text(node.header)).type(name)?.methods?.firstOrNull { it.name == function }
		if (inline?.body != null) return changes.edit(node.header) { text ->
			val file = CppFile.parse(text)
			file.type(name)?.methods?.firstOrNull { it.name == function }?.body?.let { CppEdits.statement(text, file.code, it, lines) }
		}
		val source = node.source
		if (source != null && inline != null) {
			val isDefined = CppEdits.definitions(CppFile.parse(changes.text(source)), node.type).any { it.name == function }
			if (!isDefined) return define(function, "void", emptyList(), lines)
			return changes.edit(source) { text ->
				val file = CppFile.parse(text)
				CppEdits.definitions(file, node.type).first { it.name == function }.let { CppEdits.statement(text, file.code, it.body, lines) }
			}
		}
		if (inline == null) function(Access.PRIVATE, function, "void", emptyList(), lines)
	}
}
