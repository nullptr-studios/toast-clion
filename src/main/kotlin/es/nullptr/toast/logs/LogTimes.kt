package es.nullptr.toast.logs

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

object LogTimes {
	private val CLOCK: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault())
	private val FULL: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneId.systemDefault())

	private fun instant(nanos: Long) = Instant.ofEpochSecond(Math.floorDiv(nanos, 1_000_000_000L), Math.floorMod(nanos, 1_000_000_000L))

	fun clock(nanos: Long): String = CLOCK.format(instant(nanos))
	fun full(nanos: Long): String = FULL.format(instant(nanos))

	fun offset(nanos: Long, origin: Long): String {
		val ms = maxOf(nanos - origin, 0) / 1_000_000
		return when {
			ms >= 3_600_000 -> "+%dh%02dm%02ds".format(ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60)
			ms >= 60_000 -> "+%dm%02d.%03ds".format(ms / 60_000, ms / 1000 % 60, ms % 1000)
			else -> "+%d.%03ds".format(ms / 1000, ms % 1000)
		}
	}
}
