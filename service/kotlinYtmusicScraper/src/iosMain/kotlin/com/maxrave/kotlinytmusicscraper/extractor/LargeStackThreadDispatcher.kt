package com.maxrave.kotlinytmusicscraper.extractor

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.alloc
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import platform.posix.pthread_attr_init
import platform.posix.pthread_attr_setstacksize
import platform.posix.pthread_attr_t
import platform.posix.pthread_create
import platform.posix.pthread_detach
import platform.posix.pthread_tVar
import kotlin.coroutines.CoroutineContext

/**
 * One thread with a big stack that runs every task dispatched to it, in order.
 *
 * QuickJS runs YouTube's n-transform on the native stack, and when that overruns the process dies
 * (no JS error, no exception). Kotlin/Native's `newSingleThreadContext` cannot size the stack, so
 * the thread is a pthread created with `pthread_attr_setstacksize`. Same job as the JVM's 32 MB
 * `QuickJs` thread in `FaradayJsDecoder`.
 */
@OptIn(ExperimentalForeignApi::class)
internal class LargeStackThreadDispatcher(
    stackBytes: Long = DEFAULT_STACK_BYTES,
) : CoroutineDispatcher() {
    private val queue = Channel<Runnable>(Channel.UNLIMITED)

    init {
        memScoped {
            val attr = alloc<pthread_attr_t>()
            check(pthread_attr_init(attr.ptr) == 0) { "pthread_attr_init failed" }
            check(pthread_attr_setstacksize(attr.ptr, stackBytes.toULong()) == 0) { "pthread_attr_setstacksize failed" }
            val thread = alloc<pthread_tVar>()
            val ref = StableRef.create(queue)
            val rc =
                pthread_create(
                    thread.ptr,
                    attr.ptr,
                    staticCFunction<COpaquePointer?, COpaquePointer?> { arg ->
                        val channel = arg!!.asStableRef<Channel<Runnable>>().get()
                        runBlocking { for (task in channel) task.run() }
                        null
                    },
                    ref.asCPointer(),
                )
            check(rc == 0) { "pthread_create failed: $rc" }
            pthread_detach(thread.value)
        }
    }

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        queue.trySend(block)
    }

    companion object {
        const val DEFAULT_STACK_BYTES = 32L * 1024L * 1024L
    }
}
