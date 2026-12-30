package es.nullptr.toast.assets

object Uid {
	const val LENGTH = 11
	private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

	fun isValid(text: String): Boolean = text.length == LENGTH && text.all { it in ALPHABET }

	fun canonical(uid: String): String =
		if (isValid(uid)) uid.dropLast(1) + ALPHABET[ALPHABET.indexOf(uid.last()) and 0b111100] else uid

	fun value(uid: String): Long {
		var bits = 0L
		for (i in 0 until LENGTH - 1) bits = bits shl 6 or ALPHABET.indexOf(uid[i]).toLong()
		return bits shl 4 or (ALPHABET.indexOf(uid.last()).toLong() shr 2)
	}

	fun of(value: Long): String = buildString {
		for (i in 0 until LENGTH - 1) append(ALPHABET[(value ushr 58 - 6 * i and 63).toInt()])
		append(ALPHABET[(value and 15 shl 2).toInt()])
	}

	fun random(): String = of(java.security.SecureRandom().nextLong())
}
