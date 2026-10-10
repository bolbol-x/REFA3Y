package com.cloudstreampc.repo

import com.cloudstreampc.db.Db
import com.cloudstreampc.db.ExtEntry
import com.cloudstreampc.db.RepoRow
import com.cloudstreampc.ext.ExtensionManager
import com.cloudstreampc.net.Net
import com.cloudstreampc.util.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

data class ParsedRepo(val name: String?, val entries: List<ExtEntry>)
data class RefreshResult(val repoId: Int, val name: String, val ok: Boolean, val count: Int = 0, val jsCount: Int = 0, val error: String? = null)

object RepositoryManager {
    private val log = LoggerFactory.getLogger("repos")
    private val lastErrors = ConcurrentHashMap<Int, String>()
    private val refreshLock = Any()

    /** First one is mandatory; order matters. */
    val SEED_URLS = listOf(
        "https://raw.githubusercontent.com/3rby22/3rby-repo/main/repo.json",
        "https://raw.githubusercontent.com/recloudstream/cloudstream-extensions/master/repo.json",
        "https://raw.githubusercontent.com/Consu93/Cloudstream-Extensions/master/repo.json",
        "https://raw.githubusercontent.com/hexated/cloudstream-extensions-hexated/master/repo.json",
        "https://raw.githubusercontent.com/likdev256/cloudstream-extensions/master/repo.json"
    )

    fun lastError(id: Int): String? = lastErrors[id]

    fun seedIfEmpty() {
        if (Db.repoCount() > 0) return
        SEED_URLS.forEach { Db.addRepo(nameFromUrl(it), it) }
        log.info("Seeded ${SEED_URLS.size} default repositories")
    }

    fun nameFromUrl(url: String): String = runCatching {
        val parts = URI(url).path.trim('/').split('/')
        if (url.contains("githubusercontent") && parts.size >= 2) "${parts[0]}/${parts[1]}" else URI(url).host ?: url
    }.getOrDefault(url)

    // ---------------- parsing ----------------
    private fun absolutize(base: String, u: String): String =
        if (u.startsWith("http://") || u.startsWith("https://")) u else runCatching { URI(base).resolve(u).toString() }.getOrDefault(u)

    private fun entry(o: JsonObject, base: String): ExtEntry? {
        val rawUrl = o.firstStr("url", "fileUrl", "downloadUrl") ?: return null
        val url = absolutize(base, rawUrl)
        val name = o.firstStr("name", "title") ?: o.firstStr("internalName") ?: url.substringAfterLast('/').substringBefore('?')
        fun list(key: String): String = when (val v = o[key]) {
            is JsonArray -> v.mapNotNull { it.str() }.joinToString(",")
            is JsonPrimitive -> v.str().orEmpty()
            else -> ""
        }
        return ExtEntry(
            internalName = o.firstStr("internalName") ?: name.replace(Regex("[^A-Za-z0-9]+"), "").ifBlank { name },
            name = name, url = url, language = o.firstStr("language", "lang") ?: "en",
            types = list("types"), tvTypes = list("tvTypes"), iconUrl = o.firstStr("iconUrl", "icon")?.let { absolutize(base, it) },
            description = o.firstStr("description"), version = o.firstStr("version")
        )
    }

    private fun entriesOf(arr: JsonArray, base: String) = arr.mapNotNull { (it as? JsonObject)?.let { o -> entry(o, base) } }

    /** Supports repo.json (pluginLists), {extensions|plugins:[..]} and bare arrays. */
    private fun parseJson(text: String, url: String): JsonElement = try {
        Utils.json.parseToJsonElement(text)
    } catch (t: Throwable) {
        throw IllegalStateException("That address did not return a JSON repository file ($url)")
    }

    fun fetchAndParse(url: String): ParsedRepo {
        val root = parseJson(Net.getText(url, 25_000), url)
        return when (root) {
            is JsonArray -> ParsedRepo(null, entriesOf(root, url))
            is JsonObject -> {
                val name = root.firstStr("name", "title")
                val lists = (root["pluginLists"] as? JsonArray)?.mapNotNull { it.str() }.orEmpty()
                val inline = root.firstArr("extensions", "plugins", "providers")
                val all = mutableListOf<ExtEntry>()
                var failures = 0
                var lastErr: Throwable? = null
                for (l in lists) {
                    val u = absolutize(url, l)
                    try {
                        when (val sub = parseJson(Net.getText(u, 25_000), u)) {
                            is JsonArray -> all += entriesOf(sub, u)
                            is JsonObject -> sub.firstArr("extensions", "plugins", "providers")?.let { all += entriesOf(it, u) }
                            else -> {}
                        }
                    } catch (t: Throwable) { failures++; lastErr = t; log.warn("Plugin list $u failed: ${Utils.friendly(t)}") }
                }
                if (inline != null) all += entriesOf(inline, url)
                if (lists.isNotEmpty() && failures == lists.size && inline == null) throw IllegalStateException("All plugin lists failed: ${Utils.friendly(lastErr!!)}")
                if (lists.isEmpty() && inline == null) throw IllegalStateException("Not a recognised repository file (no pluginLists / extensions / plugins)")
                ParsedRepo(name, all)
            }
            else -> throw IllegalStateException("Not a recognised repository file")
        }
    }

    // ---------------- operations ----------------
    fun refresh(repo: RepoRow): RefreshResult {
        return try {
            val parsed = fetchAndParse(repo.url)
            val removed = synchronized(refreshLock) {
                val ids = Db.replaceRepoExtensions(repo.id, parsed.entries, repo.enabled)
                Db.touchRepo(repo.id)
                parsed.name?.takeIf { repo.name == nameFromUrl(repo.url) && it != repo.name }?.let { Db.updateRepoName(repo.id, it) }
                ids
            }
            ExtensionManager.dropMany(removed)
            lastErrors.remove(repo.id)
            val js = parsed.entries.count { it.url.substringBefore('?').lowercase().endsWith(".js") }
            log.info("Refreshed '${repo.name}': ${parsed.entries.size} entries, $js JavaScript")
            RefreshResult(repo.id, repo.name, true, parsed.entries.size, js)
        } catch (t: Throwable) {
            val msg = Utils.friendly(t)
            lastErrors[repo.id] = msg
            log.warn("Refresh of '${repo.name}' failed: $msg")
            RefreshResult(repo.id, repo.name, false, error = msg)
        }
    }

    /** Refresh all enabled... (all) repos in parallel (bounded). Never throws. */
    suspend fun refreshAll(): List<RefreshResult> = coroutineScope {
        val gate = kotlinx.coroutines.sync.Semaphore(3)
        Db.repos().map { r ->
            async(Dispatchers.IO) {
                gate.acquire()
                try { withTimeoutOrNull(120_000) { refresh(r) } ?: RefreshResult(r.id, r.name, false, error = "timed out") }
                finally { gate.release() }
            }
        }.awaitAll()
    }

    /** Validate by actually parsing, then store. Returns (repo id, result). */
    fun add(url: String): Pair<Int, RefreshResult> {
        val u = url.trim()
        require(u.startsWith("http://") || u.startsWith("https://")) { "Please enter a full http(s) URL" }
        Db.repoByUrl(u)?.let { throw IllegalStateException("That repository is already in the list (${it.name})") }
        val parsed = fetchAndParse(u)   // throws with a readable message if invalid
        val id = Db.addRepo(parsed.name ?: nameFromUrl(u), u)
        val repo = Db.repo(id)!!
        return id to refresh(repo)
    }

    fun toggle(id: Int, enabled: Boolean) { Db.setRepoEnabled(id, enabled); ExtensionManager.dropAll() }
    fun remove(id: Int) { Db.removeRepo(id); lastErrors.remove(id); ExtensionManager.dropAll() }
}
