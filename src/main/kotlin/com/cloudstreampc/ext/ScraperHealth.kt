package com.cloudstreampc.ext

import com.cloudstreampc.db.ExtRow
import kotlinx.serialization.json.*
import java.util.concurrent.ConcurrentHashMap

/**
 * Scraper health: what each enabled extension did the last times it was asked (home, search, title details, links).
 * Kept in memory and reset when the PC app restarts. Nothing leaves the PC.
 */
object ScraperHealth {
    private const val RECENT = 10          // how many recent calls decide "failing"
    private const val SLOW_MS = 8_000L     // an average above this is "slow"

    private class Stat {
        var ok = 0
        var fail = 0
        var totalMs = 0L
        var lastAt = 0L
        var lastOkAt = 0L
        var lastErrAt = 0L
        var lastError = ""
        val recent = ArrayDeque<Boolean>()
    }

    private val stats = ConcurrentHashMap<String, Stat>()

    @Synchronized
    fun record(internalName: String, ok: Boolean, ms: Long, error: String?) {
        val s = stats.getOrPut(internalName) { Stat() }
        val now = System.currentTimeMillis()
        if (ok) { s.ok++; s.lastOkAt = now } else { s.fail++; s.lastErrAt = now; s.lastError = (error ?: "unknown error").take(240) }
        s.totalMs += ms
        s.lastAt = now
        s.recent.addLast(ok)
        while (s.recent.size > RECENT) s.recent.removeFirst()
    }

    private fun statusOf(s: Stat?, paused: Boolean): String {
        if (paused) return "paused"
        if (s == null || s.ok + s.fail == 0) return "idle"
        val lastThreeFailed = s.recent.size >= 3 && s.recent.takeLast(3).none { it }
        val mostlyFailed = s.recent.size >= 5 && s.recent.count { !it } * 2 >= s.recent.size
        if (lastThreeFailed || mostlyFailed) return "failing"
        if (s.totalMs / (s.ok + s.fail) >= SLOW_MS) return "slow"
        return "ok"
    }

    /** One row per enabled extension. [paused] = the site timed out recently and is skipped for a while. */
    @Synchronized
    fun report(exts: List<ExtRow>, paused: (ExtRow) -> Boolean): JsonArray = buildJsonArray {
        for (e in exts) {
            val s = stats[e.internalName]
            val calls = (s?.ok ?: 0) + (s?.fail ?: 0)
            add(buildJsonObject {
                put("internalName", e.internalName)
                put("name", e.name)
                put("language", e.language)
                put("status", statusOf(s, paused(e)))
                put("calls", calls)
                put("ok", s?.ok ?: 0)
                put("fail", s?.fail ?: 0)
                put("avgMs", if (s != null && calls > 0) s.totalMs / calls else 0L)
                put("lastAt", s?.lastAt ?: 0L)
                put("lastOkAt", s?.lastOkAt ?: 0L)
                put("lastErrAt", s?.lastErrAt ?: 0L)
                put("lastError", s?.lastError ?: "")
            })
        }
    }
}
