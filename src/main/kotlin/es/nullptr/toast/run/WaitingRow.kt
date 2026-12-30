package es.nullptr.toast.run

import com.intellij.build.BuildProgressListener
import com.intellij.build.FilePosition
import com.intellij.build.events.BuildEvent
import com.intellij.build.events.EventResult
import com.intellij.build.events.FinishEvent
import com.intellij.build.events.MessageEvent
import com.intellij.build.events.OutputBuildEvent
import com.intellij.build.events.StartEvent
import com.intellij.build.events.impl.FailureResultImpl
import com.intellij.build.events.impl.SkippedResultImpl
import com.intellij.build.events.impl.SuccessResultImpl

class WaitingRow(private val listener: BuildProgressListener, private val build: Any, private val title: String, private val now: () -> Long = System::currentTimeMillis) {
	private val id = Any()
	private var hasBegun = false

	init {
		send(StartEvent.builder(id, title).withParentId(build).withTime(0L).build())
		end(SkippedResultImpl(), 0L)
	}

	fun begin() {
		if (hasBegun) return
		hasBegun = true
		end(SuccessResultImpl(), now())
		end(SuccessResultImpl(), 0L)
	}

	fun output(text: String) = send(OutputBuildEvent.builder(text).withParentId(id).build())

	fun message(text: String, details: String, kind: MessageEvent.Kind, position: FilePosition?) {
		val event = MessageEvent.builder(text, kind).withParentId(id).withDescription(details)
		send((if (position == null) event else event.withFilePosition(position)).build())
	}

	fun finish() = end(SuccessResultImpl(), now())
	fun fail() = end(FailureResultImpl(), now())
	fun cancel() = end(SkippedResultImpl(), if (hasBegun) now() else 0L)

	private fun end(result: EventResult, time: Long) = send(FinishEvent.builder(id, title, result).withParentId(build).withTime(time).build())

	private fun send(event: BuildEvent) = listener.onEvent(build, event)
}