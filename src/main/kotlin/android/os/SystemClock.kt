package android.os

object SystemClock {
    private val start = System.nanoTime()
    @JvmStatic fun uptimeMillis(): Long = (System.nanoTime() - start) / 1_000_000
    @JvmStatic fun elapsedRealtime(): Long = uptimeMillis()
    @JvmStatic fun sleep(ms: Long) { Thread.sleep(ms) }
}
