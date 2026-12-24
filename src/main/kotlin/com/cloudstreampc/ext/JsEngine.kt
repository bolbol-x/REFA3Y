package com.cloudstreampc.ext

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.evaluate
import kotlinx.coroutines.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * THE ONLY FILE THAT TOUCHES THE QUICKJS BINDING.
 *
 * Binding: io.github.dokar3:quickjs-kt-jvm (bundles windows_x64 / linux / macOS natives).
 * (wang.harlon.quickjs:wrapper-java ships no desktop natives, so it cannot run on a Windows JVM.)
 * If you swap binding versions/libraries, adjust ONLY this file. Contract used by the rest of the app:
 *   - JsEngine(name)                      one isolated QuickJS runtime, pinned to one dedicated thread
 *   - bridge(name) { args -> String }     register a synchronous JS->JVM function (string in/out)
 *   - eval(code, timeoutMs): String?      evaluate; if the result is a Promise it is awaited
 *                                         (the binding drains pending jobs / microtasks itself)
 *   - close()
 */
class JsEngine(val name: String) {
    private val thread = Executors.newSingleThreadExecutor { r -> Thread(r, "js-$name").apply { isDaemon = true } }
    private val dispatcher = thread.asCoroutineDispatcher()
    private val scope = CoroutineScope(dispatcher + SupervisorJob())
    private var qjs: QuickJs? = null
    @Volatile var broken = false
        private set

    init {
        runBlocking(dispatcher) {
            qjs = QuickJs.create(jobDispatcher = dispatcher).also {
                it.memoryLimit = 256L * 1024 * 1024
                it.maxStackSize = 2L * 1024 * 1024
            }
        }
    }

    /** Register a synchronous bridge function. All args arrive as Strings (or null), result is a String. */
    fun bridge(fnName: String, block: (args: List<String?>) -> String?) {
        val q = qjs ?: error("engine closed")
        q.function(fnName) { args: Array<Any?> -> block(args.map { it?.toString() }) ?: "" }
    }

    /**
     * Evaluate code on the engine thread with a hard wall-clock timeout.
     * Promises are awaited. Throws on JS error / timeout (and poisons the engine on timeout).
     */
    fun eval(code: String, timeoutMs: Long, filename: String = "main.js"): String? {
        val q = qjs ?: error("engine closed")
        if (broken) error("engine is broken after a previous timeout; reload the extension")
        val job = scope.async { Box(q.evaluate<Any?>(code, filename)?.toString()) }
        val box = runBlocking {
            withTimeoutOrNull(timeoutMs) { job.await() } ?: run {
                broken = true
                runCatching { q.interruptEvaluation() }
                job.cancel()
                throw java.util.concurrent.TimeoutException("extension call timed out after ${timeoutMs / 1000}s")
            }
        }
        return box.value
    }

    private class Box(val value: String?)

    /**
     * Closing the native runtime while another thread is still inside it (a timed-out call stuck in an HTTP request)
     * can crash the whole JVM. So: interrupt, then close on the engine's own thread once whatever it is running has returned.
     */
    fun close() {
        broken = true
        val q = qjs
        qjs = null
        runCatching { q?.interruptEvaluation() }
        runCatching { scope.cancel() }
        Thread({
            runCatching { runBlocking { withTimeoutOrNull(90_000) { withContext(dispatcher) { q?.close() } } } }
            thread.shutdown()
        }, "js-close-$name").apply { isDaemon = true; start() }
    }
}
