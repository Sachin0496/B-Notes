package com.lenskart.bnotes.speech

import java.io.Closeable
import java.util.ArrayDeque
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** One model instance and its speaker cache belong to exactly one recording at a time. */
interface StreamingSpeakers : Closeable {
    fun push(samples: FloatArray): List<DiarizationSpan>
    fun finish(): List<DiarizationSpan>
    fun reset()
}

/**
 * Keep LiteRT compilation, inference, and teardown on a single GPU thread.
 * Only the decoder thread writes the timeline or invokes callbacks. At most 12
 * input frames can be in flight. A slow GPU applies backpressure without
 * losing samples or creating an unbounded work queue during fast file reads.
 */
internal class SpeakerWorker(
    factory: () -> StreamingSpeakers,
    private val consume: (List<DiarizationSpan>) -> Unit
) : Closeable {
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "speaker-gpu") }
    private val model = executor.submit<StreamingSpeakers> { factory() }
    private val pending = ArrayDeque<Future<List<DiarizationSpan>>>()
    private var finished = false
    val pendingCount: Int get() = pending.size

    fun ready() { model.await() }

    fun offer(frame: FloatArray) {
        check(!finished)
        while (pending.size >= 12 || pending.peek()?.isDone == true) take()
        val audio = frame.copyOf()
        pending.add(executor.submit<List<DiarizationSpan>> { model.await().push(audio) })
    }

    private fun take() {
        val spans = pending.removeFirst().await()
        if (spans.isNotEmpty()) consume(spans)
    }

    fun drain() {
        while (pending.isNotEmpty()) take()
    }

    fun finish() {
        if (finished) return
        finished = true
        drain()
        val tail = executor.submit<List<DiarizationSpan>> { model.await().finish() }.await()
        if (tail.isNotEmpty()) consume(tail)
    }

    fun reset() {
        drain()
        executor.submit { model.await().reset() }.await()
        finished = false
    }

    override fun close() {
        if (executor.isShutdown) return
        pending.forEach { it.cancel(false) }
        pending.clear()
        try {
            executor.submit {
                // A failed initialization has no model to release.
                val opened = try { model.get() } catch (_: ExecutionException) { null }
                opened?.close()
            }.await()
        } finally {
            executor.shutdown()
        }
    }

    private fun <T> Future<T>.await(): T = try {
        get()
    } catch (error: ExecutionException) {
        throw error.cause ?: error
    }
}
