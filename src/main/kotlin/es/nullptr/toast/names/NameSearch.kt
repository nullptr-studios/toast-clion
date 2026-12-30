package es.nullptr.toast.names

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import es.nullptr.toast.messages.MessageScanner

class Found(val word: String, val range: TextRange, val names: List<Name>)

class NameSearch(private val project: Project) {
	private val context = NameContext(project)
	val types: Types get() = context.types

	fun occurrences(file: VirtualFile, text: CharSequence, words: Collection<String>): List<Occurrence> = when (file.extension?.lowercase()) {
		in MessageScanner.CPP_FILES -> CppNames(types, text).occurrences(words)
		"lua" -> LuaNames(context, context.script(file, text)).occurrences(words)
		"tnode" -> TnodeNames(context, text).occurrences(words)
		else -> emptyList()
	}

	fun at(file: VirtualFile, text: CharSequence, offset: Int): Found? {
		val (word, range) = wordAt(text, offset) ?: return null
		val names = occurrences(file, text, listOf(word)).firstOrNull { it.range == range }?.meaning?.names.orEmpty()
		return if (names.isEmpty()) null else Found(word, range, names.sortedBy { it is ScriptName })
	}

	fun uses(name: Name): List<Use> = uses(listOf(name)).getValue(name)

	fun uses(names: Collection<Name>): Map<Name, List<Use>> {
		val found = names.associateWith { ArrayList<Use>() }
		val byWord = names.flatMap { name -> setOf(name.name, name.lua, "m_" + name.lua).map { it to name } }.groupBy({ it.first }, { it.second })
		for (file in WordIndex.files(project, byWord.keys)) {
			ProgressManager.checkCanceled()
			val text = textOf(file)
			for (occurrence in occurrences(file, text, byWord.keys)) {
				for (name in byWord[occurrence.range.subSequence(text).toString()].orEmpty()) {
					val isCertain = name in occurrence.meaning.names
					if (isCertain || isPossible(name, occurrence.meaning)) found.getValue(name) += Use(file, occurrence.range, occurrence.kind, isCertain, occurrence.meaning.names - name)
				}
			}
		}
		return found
	}

	private fun isPossible(name: Name, meaning: Meaning): Boolean {
		val within = meaning.within ?: return false
		if (within.isEmpty()) return true
		return when (name) {
			is TypeName -> false
			is MemberName -> within.any { types.isA(name.owner, it) }
			is ScriptName -> name.kind == ScriptKind.FUNCTION && context.script(name.script).self.let { self -> self.isEmpty() || self.any { type -> within.any { types.isA(type, it) || types.isA(it, type) } } }
		}
	}

	fun owner(name: Name): VirtualFile? = when (name) {
		is TypeName -> types.type(name.full)?.file
		is MemberName -> types.type(name.owner)?.file
		is ScriptName -> name.script
	}

	fun taken(name: Name): Map<String, String> {
		val taken = HashMap<String, String>()
		fun add(type: TypeInfo) {
			for (member in type.members.values) {
				taken.putIfAbsent(member.name, type.full)
				if (member.kind == MemberKind.FIELD) taken.putIfAbsent(member.name.removePrefix("m_"), type.full)
			}
		}
		when (name) {
			is TypeName -> types.all.forEach { taken.putIfAbsent(it.name, it.full) }
			is MemberName -> (types.derived(name.owner) + types.chain(name.owner)).forEach(::add)
			is ScriptName -> {
				val script = context.script(name.script)
				script.members.keys.forEach { taken[it] = name.script.name }
				script.self.flatMap { types.chain(it) }.forEach(::add)
			}
		}
		taken -= setOf(name.name, name.lua)
		return taken
	}

	companion object {
		fun wordAt(text: CharSequence, offset: Int): Pair<String, TextRange>? {
			if (offset > text.length) return null
			var from = offset
			while (from > 0 && WordIndex.isPart(text[from - 1])) from--
			var to = offset
			while (to < text.length && WordIndex.isPart(text[to])) to++
			return if (from == to || text[from].isDigit()) null else text.subSequence(from, to).toString() to TextRange(from, to)
		}
	}
}
