package es.nullptr.toast.logs

import java.util.Collections
import java.util.IdentityHashMap

class Folds {
	class Row(val position: Int, val offset: Int = 0, val count: Int = 1, val isFolded: Boolean = false)

	private class Group(val start: Int, val first: LogEntry, var isFolded: Boolean, var hiddenBefore: Int) {
		var count = 2
		val hidden get() = if (isFolded) count - 1 else 0
		val row get() = start - hiddenBefore
	}

	var isOn = true

	private val groups = ArrayList<Group>()

	private val opened: MutableSet<LogEntry> = Collections.newSetFromMap(IdentityHashMap())
	private var size = 0
	private var hidden = 0
	private var last: LogEntry? = null
	private var isInGroup = false

	val rows: Int get() = size - hidden

	fun reset(entries: List<LogEntry>) {
		groups.clear()
		size = 0
		hidden = 0
		last = null
		isInGroup = false
		entries.forEach(::add)
	}

	fun forget() = opened.clear()

	fun add(entry: LogEntry) {
		val before = last
		if (isOn && before != null && entry.file.isNotEmpty() && entry.line == before.line && entry.file == before.file) {
			if (isInGroup) groups.last().let {
				it.count++
				if (it.isFolded) hidden++
			} else {
				groups += Group(size - 1, before, before !in opened, hidden).also { hidden += it.hidden }
				isInGroup = true
			}
		} else isInGroup = false
		last = entry
		size++
	}

	private inline fun groupBefore(place: Int, start: (Group) -> Int): Int {
		var from = 0
		var to = groups.size
		while (from < to) {
			val middle = (from + to) ushr 1
			if (start(groups[middle]) <= place) from = middle + 1 else to = middle
		}
		return from - 1
	}

	private fun groupOf(position: Int): Int = groupBefore(position) { it.start }.let { i -> if (i >= 0 && position < groups[i].start + groups[i].count) i else -1 }

	fun at(row: Int): Row {
		val group = groups.getOrNull(groupBefore(row) { it.row }) ?: return Row(row)
		val offset = row - group.row
		val shown = if (group.isFolded) 1 else group.count
		return if (offset < shown) Row(group.start + offset, offset, group.count, group.isFolded) else Row(group.start + group.count + offset - shown)
	}

	fun rowOf(position: Int): Int {
		val group = groups.getOrNull(groupBefore(position) { it.start }) ?: return position
		return if (position < group.start + group.count) group.row + (if (group.isFolded) 0 else position - group.start) else position - group.hiddenBefore - group.hidden
	}

	fun placeOf(position: Int): Pair<Int, Int>? = groups.getOrNull(groupOf(position))?.let { position - it.start + 1 to it.count }

	fun fold(position: Int, isFolded: Boolean): Boolean {
		val index = groupOf(position)
		val group = groups.getOrNull(index)?.takeIf { it.isFolded != isFolded } ?: return false
		set(group, isFolded)
		recount(index)
		return true
	}

	fun foldAll(isFolded: Boolean) {
		groups.forEach { set(it, isFolded) }
		recount(0)
	}

	private fun set(group: Group, isFolded: Boolean) {
		group.isFolded = isFolded
		if (isFolded) opened -= group.first else opened += group.first
	}

	private fun recount(from: Int) {
		var before = groups.getOrNull(from)?.hiddenBefore ?: 0
		for (i in from until groups.size) {
			groups[i].hiddenBefore = before
			before += groups[i].hidden
		}
		hidden = before
	}
}
