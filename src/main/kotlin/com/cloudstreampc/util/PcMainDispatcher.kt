package com.cloudstreampc.util

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.internal.MainDispatcherFactory
import java.util.concurrent.Executors
import kotlin.coroutines.CoroutineContext

/**
 * Android plugins call `Dispatchers.Main`. A PC has no Android main looper, so we provide a plain
 * single-thread "main" dispatcher (no AWT/Swing needed, works on headless machines too).
 * Registered through META-INF/services/kotlinx.coroutines.internal.MainDispatcherFactory.
 */
@OptIn(InternalCoroutinesApi::class, ExperimentalCoroutinesApi::class)
class PcMainDispatcherFactory : MainDispatcherFactory {
    override val loadPriority: Int get() = 1000
    override fun createDispatcher(allFactories: List<MainDispatcherFactory>): MainCoroutineDispatcher = PcMainDispatcher
    override fun hintOnError(): String = "CloudStreamPC main dispatcher"
}

@OptIn(InternalCoroutinesApi::class)
object PcMainDispatcher : MainCoroutineDispatcher() {
    private val thread: CoroutineDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "cspc-main").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    override val immediate: MainCoroutineDispatcher get() = this
    override fun dispatch(context: CoroutineContext, block: Runnable) = thread.dispatch(context, block)
    override fun toString() = "Dispatchers.Main[cspc]"
}
