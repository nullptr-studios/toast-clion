package es.nullptr.toast.tnode

import com.intellij.lexer.LexerBase
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import es.nullptr.toast.assets.Uid

class TnodeLexer : LexerBase() {
	private enum class State {
		LINE, NODE, TYPE_KEY, TYPE_EQUALS, TYPE, HEADER_END, FIELD_TYPE,
		UID_EQUALS, STRING_EQUALS, PLAIN_EQUALS, SIGNAL_EQUALS, LUA_EQUALS,
		UID, STRING, PLAIN, SIGNAL, LUA,
		LUA_PATH, OVERRIDE_UID, OVERRIDE_REST, REST
	}

	private var buffer: CharSequence = ""
	private var start = 0
	private var end = 0
	private var limit = 0
	private var before = State.LINE
	private var after = State.LINE
	private var type: IElementType? = null

	override fun start(buffer: CharSequence, startOffset: Int, endOffset: Int, initialState: Int) {
		this.buffer = buffer
		start = startOffset
		end = startOffset
		limit = endOffset
		after = State.entries[initialState]
		advance()
	}

	override fun getState() = before.ordinal
	override fun getTokenType() = type
	override fun getTokenStart() = start
	override fun getTokenEnd() = end
	override fun getBufferSequence() = buffer
	override fun getBufferEnd() = limit

	private inline fun runWhile(from: Int, condition: (Char) -> Boolean): Int {
		var at = from
		while (at < limit && condition(buffer[at])) at++
		return at
	}

	private fun isSpace(c: Char) = c == ' ' || c == '\t' || c == '\r' || c == '\u000B' || c == '\u000C'

	private fun word(from: Int, stops: String = "") = runWhile(from) { !isSpace(it) && it != '\n' && it !in stops }

	private fun set(token: IElementType, to: Int, next: State = before) {
		type = token
		end = to
		after = next
	}

	override fun advance() {
		start = end
		before = after
		if (start >= limit) {
			type = null
			return
		}
		val c = buffer[start]
		if (c == '\n') return set(TnodeTokens.NEWLINE, start + 1, State.LINE)
		if (isSpace(c)) return set(TokenType.WHITE_SPACE, runWhile(start, ::isSpace))
		if (c == '\\') {
			val line = runWhile(start + 1, ::isSpace)
			if (line < limit && buffer[line] == '\n') return set(TnodeTokens.CONTINUATION, line + 1)
		}
		when (before) {
			State.LINE -> line(c)
			State.NODE -> if (c == ']') set(TnodeTokens.CLOSE, start + 1, State.REST) else set(TnodeTokens.NODE_NAME, word(start, "]"), State.TYPE_KEY)
			State.TYPE_KEY -> {
				val to = word(start, "=]")
				if (buffer.substring(start, to) == "type") set(TnodeTokens.TYPE_KEY, to, State.TYPE_EQUALS)
				else if (c == ']') set(TnodeTokens.CLOSE, start + 1, State.REST)
				else bad(maxOf(to, start + 1))
			}
			State.TYPE_EQUALS -> equals(c, State.TYPE)
			State.TYPE -> if (c == ']') set(TnodeTokens.CLOSE, start + 1, State.REST) else set(TnodeTokens.TYPE_NAME, word(start, "]"), State.HEADER_END)
			State.HEADER_END -> if (c == ']') set(TnodeTokens.CLOSE, start + 1, State.REST) else bad(word(start, "]"))
			State.FIELD_TYPE -> if (c == '@') fieldType() else bad(word(start))
			State.UID_EQUALS -> equals(c, State.UID)
			State.STRING_EQUALS -> equals(c, State.STRING)
			State.PLAIN_EQUALS -> equals(c, State.PLAIN)
			State.SIGNAL_EQUALS -> equals(c, State.SIGNAL)
			State.LUA_EQUALS -> equals(c, State.LUA)
			State.UID, State.PLAIN, State.SIGNAL, State.LUA, State.STRING -> value(c)
			State.LUA_PATH -> set(TnodeTokens.LUA_PATH, word(start, "="), State.LUA_EQUALS)
			State.OVERRIDE_UID -> {
				val to = word(start, "#")
				if (Uid.isValid(buffer.substring(start, to))) set(TnodeTokens.UID, to, State.OVERRIDE_REST) else bad(maxOf(to, start + 1))
			}
			State.OVERRIDE_REST -> if (c == '#') set(TnodeTokens.OCCURRENCE, word(start)) else set(TnodeTokens.FIELD_NAME, word(start), State.FIELD_TYPE)
			State.REST -> bad(word(start))
		}
	}

	private fun bad(to: Int) = set(TokenType.BAD_CHARACTER, to)

	private fun equals(c: Char, next: State) = if (c == '=') set(TnodeTokens.EQUALS, start + 1, next) else bad(word(start, "=]"))

	private fun line(c: Char) {
		if (c == '[') return set(TnodeTokens.OPEN, start + 1, State.NODE)
		if (c == '.') return set(TnodeTokens.GROUP_NAME, runWhile(start) { it != '\n' && it != '\r' }.let { to -> buffer.substring(start, to).trimEnd().length + start }, State.REST)
		val to = word(start)
		when (buffer.substring(start, to)) {
			"~lua" -> set(TnodeTokens.KEYWORD, to, State.LUA_PATH)
			"~override" -> set(TnodeTokens.KEYWORD, to, State.OVERRIDE_UID)
			else -> set(if (c == '~') TnodeTokens.KEYWORD else TnodeTokens.FIELD_NAME, to, State.FIELD_TYPE)
		}
	}

	private fun fieldType() {
		val to = word(start, "=")
		val next = when (buffer.substring(start + 1, to).removePrefix("array_")) {
			"uid" -> State.UID_EQUALS
			"string" -> State.STRING_EQUALS
			"signal" -> State.SIGNAL_EQUALS
			else -> State.PLAIN_EQUALS
		}
		set(TnodeTokens.FIELD_TYPE, to, next)
	}

	private fun value(c: Char) {
		if (c == '"') {
			var at = start + 1
			while (at < limit && buffer[at] != '\n') {
				if (buffer[at] == '"') return set(TnodeTokens.STRING, at + 1)
				at += if (buffer[at] == '\\' && at + 1 < limit && buffer[at + 1] != '\n') 2 else 1
			}
			return set(TnodeTokens.STRING, minOf(at, limit))
		}
		val to = word(start)
		val text = buffer.substring(start, to)
		val token = when {
			before != State.STRING && before != State.PLAIN && Uid.isValid(text) -> TnodeTokens.UID
			text == "true" || text == "false" -> TnodeTokens.BOOLEAN
			text.toDoubleOrNull() != null -> TnodeTokens.NUMBER
			else -> TnodeTokens.TEXT
		}
		set(token, to)
	}

	private fun CharSequence.substring(from: Int, to: Int) = subSequence(from, to).toString()

	companion object {
		fun fileOf(project: Project, text: String): TnodeFile =
			PsiFileFactory.getInstance(project).createFileFromText("a.tnode", TnodeFileType, text) as TnodeFile
	}
}
