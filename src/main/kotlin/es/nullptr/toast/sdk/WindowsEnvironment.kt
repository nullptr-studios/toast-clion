package es.nullptr.toast.sdk

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT

internal object WindowsEnvironment {
	private const val CURRENT_USER = -0x7FFFFFFFL
	private const val STRINGS = 2
	private const val LONGEST = 65536L

	private val getValue by lazy {
		Linker.nativeLinker().downcallHandle(SymbolLookup.libraryLookup("advapi32", Arena.global()).findOrThrow("RegGetValueW"),
			FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS, ADDRESS))
	}

	fun get(name: String): String? = Arena.ofConfined().use { arena ->
		val text = arena.allocate(LONGEST)
		val size = arena.allocateFrom(JAVA_INT, LONGEST.toInt())
		val error = getValue.invokeWithArguments(MemorySegment.ofAddress(CURRENT_USER), arena.allocateFrom("Environment", Charsets.UTF_16LE),
			arena.allocateFrom(name, Charsets.UTF_16LE), STRINGS, MemorySegment.NULL, text, size) as Int
		if (error == 0) text.getString(0, Charsets.UTF_16LE) else null
	}
}