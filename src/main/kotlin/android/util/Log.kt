package android.util

import org.slf4j.LoggerFactory

/** android.util.Log on a PC: goes to the CloudStreamPC log (debug level for d/v, so plugins don't spam the console). */
object Log {
    private val log = LoggerFactory.getLogger("plugin")
    @JvmStatic fun v(tag: String?, msg: String?): Int { log.debug("[{}] {}", tag, msg); return 0 }
    @JvmStatic fun d(tag: String?, msg: String?): Int { log.debug("[{}] {}", tag, msg); return 0 }
    @JvmStatic fun i(tag: String?, msg: String?): Int { log.info("[{}] {}", tag, msg); return 0 }
    @JvmStatic fun w(tag: String?, msg: String?): Int { log.warn("[{}] {}", tag, msg); return 0 }
    @JvmStatic fun w(tag: String?, msg: String?, t: Throwable?): Int { log.warn("[$tag] $msg", t); return 0 }
    @JvmStatic fun e(tag: String?, msg: String?): Int { log.warn("[{}] {}", tag, msg); return 0 }
    @JvmStatic fun e(tag: String?, msg: String?, t: Throwable?): Int { log.warn("[$tag] $msg", t); return 0 }
    @JvmStatic fun getStackTraceString(t: Throwable?): String = t?.stackTraceToString() ?: ""
}
