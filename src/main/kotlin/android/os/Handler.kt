package android.os

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** android.os.Handler on a PC: runs posted work on a small daemon thread pool. */
open class Handler(@Suppress("UNUSED_PARAMETER") looper: Looper?) {
    constructor() : this(null)

    private val pending = ConcurrentHashMap<Runnable, MutableList<ScheduledFuture<*>>>()

    fun post(r: Runnable): Boolean = postDelayed(r, 0)

    fun postDelayed(r: Runnable, delayMillis: Long): Boolean {
        val f = pool.schedule({ try { r.run() } catch (t: Throwable) { /* a plugin's UI callback must never kill the server */ } }, delayMillis.coerceAtLeast(0), TimeUnit.MILLISECONDS)
        pending.getOrPut(r) { java.util.Collections.synchronizedList(ArrayList()) }.add(f)
        return true
    }

    fun removeCallbacks(r: Runnable) { pending.remove(r)?.forEach { it.cancel(false) } }
    fun removeCallbacksAndMessages(token: Any?) { pending.keys.toList().forEach { removeCallbacks(it) } }

    companion object {
        private val pool = Executors.newScheduledThreadPool(2) { r -> Thread(r, "android-handler").apply { isDaemon = true } }
    }
}
