package com.cloudstreampc.db

import com.cloudstreampc.util.Utils
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.inList
import org.jetbrains.exposed.sql.SqlExpressionBuilder.lessEq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.like
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.transaction
import org.slf4j.LoggerFactory
import org.sqlite.SQLiteConfig
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

object Repos : Table("repos") {
    val id = integer("id").autoIncrement()
    val name = text("name")
    val url = text("url")
    val enabled = bool("enabled").default(true)
    val lastUpdated = long("lastUpdated").default(0)
    override val primaryKey = PrimaryKey(id)
}

object Extensions : Table("extensions") {
    val id = integer("id").autoIncrement()
    val repoId = integer("repoId").nullable()
    val internalName = text("internalName")
    val name = text("name")
    val url = text("url")
    val language = text("language").default("en")
    val types = text("types").default("")
    val tvTypes = text("tvTypes").default("")
    val iconUrl = text("iconUrl").nullable()
    val description = text("description").nullable()
    val version = text("version").nullable()
    val isJs = bool("isJs").default(false)
    val builtin = bool("builtin").default(false)
    val enabled = bool("enabled").default(true)
    override val primaryKey = PrimaryKey(id)
}

object History : Table("history") {
    val id = integer("id").autoIncrement()
    val kind = varchar("kind", 16)
    val extName = text("extName").nullable()
    val extInternal = text("extInternal").nullable()
    val title = text("title")
    val url = text("url").nullable()
    val poster = text("poster").nullable()
    val createdAt = long("createdAt")
    override val primaryKey = PrimaryKey(id)
}

/** One row per episode (ext + episode data) so every episode in a list can show how far you got. */
object EpProgress : Table("ep_progress") {
    val key = varchar("key", 64)
    val positionMs = long("positionMs").default(0)
    val durationMs = long("durationMs").default(0)
    val finished = bool("finished").default(false)
    val updatedAt = long("updatedAt")
    override val primaryKey = PrimaryKey(key)
}

/** "Watch later" list. kind = group (a title found on the user's sources) or catalog (a title from the built-in Marvel/DC/Disney/Cartoon lists). */
object WatchLater : Table("watch_later") {
    val key = varchar("key", 64)
    val title = text("title")
    val poster = text("poster").nullable()
    val kind = varchar("kind", 16)
    val payload = text("payload")
    val addedAt = long("addedAt")
    override val primaryKey = PrimaryKey(key)
}

object Progress : Table("progress") {
    val key = varchar("key", 64)
    val ext = text("ext")
    val url = text("url")
    val title = text("title")
    val epName = text("epName").nullable()
    val poster = text("poster").nullable()
    val data = text("data")
    val state = text("state")
    val positionMs = long("positionMs").default(0)
    val durationMs = long("durationMs").default(0)
    val updatedAt = long("updatedAt")
    override val primaryKey = PrimaryKey(key)
}

object Settings : Table("settings") {
    val key = varchar("key", 64)
    val value = text("value")
    override val primaryKey = PrimaryKey(key)
}

data class RepoRow(val id: Int, val name: String, val url: String, val enabled: Boolean, val lastUpdated: Long)
data class ExtRow(
    val id: Int, val repoId: Int?, val internalName: String, val name: String, val url: String, val language: String,
    val types: String, val tvTypes: String, val iconUrl: String?, val description: String?, val version: String?,
    val isJs: Boolean, val builtin: Boolean, val enabled: Boolean
) {
    /** Android CloudStream plugin (.cs3): runs through the DEX bridge (dex/DexRuntime.kt). */
    val isDex: Boolean get() = !isJs && url.substringBefore('?').lowercase().endsWith(".cs3")
    val runnable: Boolean get() = isJs || isDex
}
/** Parsed extension entry from a repo file (before it hits the DB). */
data class ExtEntry(
    val internalName: String, val name: String, val url: String, val language: String, val types: String,
    val tvTypes: String, val iconUrl: String?, val description: String?, val version: String?
)
data class ProgressRow(
    val key: String, val ext: String, val url: String, val title: String, val epName: String?, val poster: String?, val data: String,
    val state: String, val positionMs: Long, val durationMs: Long, val updatedAt: Long
)
data class HistoryRow(val id: Int, val kind: String, val extName: String?, val extInternal: String?, val title: String, val url: String?, val poster: String?, val createdAt: Long)

object Db {
    private val log = LoggerFactory.getLogger("db")
    private lateinit var db: Database

    fun init() {
        runCatching { Class.forName("org.sqlite.JDBC") }   // Android's DriverManager does not discover drivers by itself
        val file = File(Utils.dataDir, "cloudstreampc.db")
        val cfg = SQLiteConfig().apply {
            setJournalMode(SQLiteConfig.JournalMode.WAL)
            setBusyTimeout(8000)
            setSynchronous(SQLiteConfig.SynchronousMode.NORMAL)
        }
        val props = cfg.toProperties()
        db = Database.connect(getNewConnection = { DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}", props) })
        TransactionManager.manager.defaultIsolationLevel = Connection.TRANSACTION_SERIALIZABLE
        transaction(db) { SchemaUtils.createMissingTablesAndColumns(Repos, Extensions, History, Settings, Progress, EpProgress, WatchLater) }
        log.info("Database ready: ${file.absolutePath}")
    }

    private fun <T> tx(block: Transaction.() -> T): T = transaction(db) { block() }

    // ---------- settings ----------
    // Settings are read on every request (PIN check, control-panel flags): keep them in memory, the database is only touched on a change.
    private val settingCache = java.util.concurrent.ConcurrentHashMap<String, java.util.Optional<String>>()
    fun getSetting(key: String): String? {
        settingCache[key]?.let { return it.orElse(null) }
        val v = tx { Settings.selectAll().where { Settings.key eq key }.firstOrNull()?.get(Settings.value) }
        settingCache[key] = java.util.Optional.ofNullable(v)
        return v
    }
    fun setSetting(key: String, value: String) {
        tx {
            Settings.deleteWhere { Settings.key eq key }
            Settings.insert { it[Settings.key] = key; it[Settings.value] = value }
        }
        settingCache[key] = java.util.Optional.of(value)
    }
    fun removeSetting(key: String) { tx { Settings.deleteWhere { Settings.key eq key } }; settingCache[key] = java.util.Optional.empty() }

    // ---------- repos ----------
    private fun ResultRow.toRepo() = RepoRow(this[Repos.id], this[Repos.name], this[Repos.url], this[Repos.enabled], this[Repos.lastUpdated])
    fun repos(): List<RepoRow> = tx { Repos.selectAll().orderBy(Repos.id).map { it.toRepo() } }
    fun repo(id: Int): RepoRow? = tx { Repos.selectAll().where { Repos.id eq id }.firstOrNull()?.toRepo() }
    fun repoCount(): Int = tx { Repos.selectAll().count().toInt() }
    fun repoByUrl(url: String): RepoRow? = tx { Repos.selectAll().where { Repos.url eq url }.firstOrNull()?.toRepo() }
    fun addRepo(name: String, url: String): Int = tx { Repos.insert { it[Repos.name] = name; it[Repos.url] = url }[Repos.id] }
    fun updateRepoName(id: Int, name: String) = tx { Repos.update({ Repos.id eq id }) { it[Repos.name] = name }; Unit }
    fun touchRepo(id: Int) = tx { Repos.update({ Repos.id eq id }) { it[lastUpdated] = System.currentTimeMillis() }; Unit }
    fun setRepoEnabled(id: Int, enabled: Boolean) = tx {
        Repos.update({ Repos.id eq id }) { it[Repos.enabled] = enabled }
        // enabling a repo switches on its JavaScript extensions; Android plugins (.cs3) stay opt-in. Disabling switches everything off.
        if (enabled) Extensions.update({ (Extensions.repoId eq id) and (Extensions.isJs eq true) }) { it[Extensions.enabled] = true }
        else Extensions.update({ Extensions.repoId eq id }) { it[Extensions.enabled] = false }
        Unit
    }
    fun removeRepo(id: Int) = tx { Extensions.deleteWhere { repoId eq id }; Repos.deleteWhere { Repos.id eq id }; Unit }

    // ---------- extensions ----------
    private fun ResultRow.toExt() = ExtRow(
        this[Extensions.id], this[Extensions.repoId], this[Extensions.internalName], this[Extensions.name], this[Extensions.url],
        this[Extensions.language], this[Extensions.types], this[Extensions.tvTypes], this[Extensions.iconUrl],
        this[Extensions.description], this[Extensions.version], this[Extensions.isJs], this[Extensions.builtin], this[Extensions.enabled]
    )
    fun extensions(): List<ExtRow> = tx { Extensions.selectAll().orderBy(Extensions.builtin to SortOrder.DESC).orderBy(Extensions.name).map { it.toExt() } }
    fun extension(id: Int): ExtRow? = tx { Extensions.selectAll().where { Extensions.id eq id }.firstOrNull()?.toExt() }
    fun extensionsOfRepo(repoId: Int): List<ExtRow> = tx { Extensions.selectAll().where { Extensions.repoId eq repoId }.map { it.toExt() } }
    fun enabledJsExtensions(): List<ExtRow> = tx {
        Extensions.selectAll().where { ((Extensions.isJs eq true) or (Extensions.url like "%.cs3%")) and (Extensions.enabled eq true) }
            .orderBy(Extensions.builtin to SortOrder.DESC).orderBy(Extensions.name).map { it.toExt() }
    }
    fun deleteExtensions(ids: List<Int>) = tx { if (ids.isNotEmpty()) Extensions.deleteWhere { Extensions.id inList ids }; Unit }
    fun setExtensionEnabled(id: Int, enabled: Boolean) = tx { Extensions.update({ Extensions.id eq id }) { it[Extensions.enabled] = enabled }; Unit }
    fun extensionCounts(): Triple<Int, Int, Int> = tx {
        val all = Extensions.selectAll().map { (it[Extensions.isJs] || it[Extensions.url].lowercase().contains(".cs3")) to it[Extensions.enabled] }
        Triple(all.size, all.count { it.first }, all.count { it.first && it.second })
    }

    /** Seed the built-in demo extension (idempotent). Always enabled unless the user switched it off. */
    fun seedBuiltin(e: ExtEntry) = tx {
        val existing = Extensions.selectAll().where { (Extensions.builtin eq true) and (Extensions.internalName eq e.internalName) }.firstOrNull()
        if (existing == null) {
            Extensions.insert {
                it[repoId] = null; it[internalName] = e.internalName; it[name] = e.name; it[url] = e.url; it[language] = e.language
                it[types] = e.types; it[tvTypes] = e.tvTypes; it[iconUrl] = e.iconUrl; it[description] = e.description
                it[version] = e.version; it[isJs] = true; it[builtin] = true; it[enabled] = true
            }
        } else {
            Extensions.update({ Extensions.id eq existing[Extensions.id] }) {
                it[name] = e.name; it[description] = e.description; it[version] = e.version; it[types] = e.types; it[tvTypes] = e.tvTypes
            }
        }
        Unit
    }

    /**
     * Replace all of a repo's extension rows with [entries].
     * URLs the user had disabled stay disabled. New JS entries are enabled; APK entries are inert (disabled).
     * Returns ids of the removed rows (so their loaded engines can be dropped).
     */
    fun replaceRepoExtensions(repoId: Int, entries: List<ExtEntry>, repoEnabled: Boolean): List<Int> = tx {
        val old = Extensions.selectAll().where { Extensions.repoId eq repoId }.map { it.toExt() }
        val disabledUrls = old.filter { !it.enabled && it.isJs }.map { it.url }.toSet()
        val enabledDex = old.filter { it.enabled && it.isDex }.map { it.url }.toSet()
        Extensions.deleteWhere { Extensions.repoId eq repoId }
        val seen = HashSet<String>()
        for (e in entries) {
            if (!seen.add(e.url)) continue
            val js = e.url.substringBefore('?').lowercase().endsWith(".js")
            Extensions.insert {
                it[Extensions.repoId] = repoId; it[internalName] = e.internalName; it[name] = e.name; it[url] = e.url
                it[language] = e.language; it[types] = e.types; it[tvTypes] = e.tvTypes; it[iconUrl] = e.iconUrl
                it[description] = e.description; it[version] = e.version; it[isJs] = js; it[builtin] = false
                it[enabled] = repoEnabled && (if (js) e.url !in disabledUrls else e.url in enabledDex)
            }
        }
        old.map { it.id }
    }

    // ---------- history ----------
    fun addHistory(kind: String, extName: String?, extInternal: String?, title: String, url: String?, poster: String?) = tx {
        History.insert {
            it[History.kind] = kind; it[History.extName] = extName; it[History.extInternal] = extInternal
            it[History.title] = title.take(300); it[History.url] = url; it[History.poster] = poster?.takeIf { p -> p.length < 6000 }
            it[createdAt] = System.currentTimeMillis()
        }
        // cap at ~500 rows
        val cutoff = History.select(History.id).orderBy(History.id, SortOrder.DESC).limit(1, 500).firstOrNull()?.get(History.id)
        if (cutoff != null) History.deleteWhere { History.id lessEq cutoff }
        Unit
    }
    fun history(limit: Int): List<HistoryRow> = tx {
        History.selectAll().orderBy(History.id, SortOrder.DESC).limit(limit.coerceIn(1, 500)).map {
            HistoryRow(it[History.id], it[History.kind], it[History.extName], it[History.extInternal], it[History.title], it[History.url], it[History.poster], it[History.createdAt])
        }
    }
    fun clearHistory() = tx { History.deleteAll(); Unit }

    // ---------- continue watching ----------
    private fun ResultRow.toProgress() = ProgressRow(
        this[Progress.key], this[Progress.ext], this[Progress.url], this[Progress.title], this[Progress.epName], this[Progress.poster],
        this[Progress.data], this[Progress.state], this[Progress.positionMs], this[Progress.durationMs], this[Progress.updatedAt]
    )
    fun progressList(limit: Int): List<ProgressRow> = tx {
        Progress.selectAll().orderBy(Progress.updatedAt, SortOrder.DESC).limit(limit.coerceIn(1, 100)).map { it.toProgress() }
    }
    fun progress(key: String): ProgressRow? = tx { Progress.selectAll().where { Progress.key eq key }.firstOrNull()?.toProgress() }
    fun saveProgress(r: ProgressRow) = tx {
        Progress.deleteWhere { Progress.key eq r.key }
        Progress.insert {
            it[key] = r.key; it[ext] = r.ext; it[url] = r.url; it[title] = r.title.take(300); it[epName] = r.epName?.take(300)
            it[poster] = r.poster?.takeIf { p -> p.length < 6000 }; it[data] = r.data; it[state] = r.state
            it[positionMs] = r.positionMs; it[durationMs] = r.durationMs; it[updatedAt] = r.updatedAt
        }
        val cutoff = Progress.select(Progress.updatedAt).orderBy(Progress.updatedAt, SortOrder.DESC).limit(1, 60).firstOrNull()?.get(Progress.updatedAt)
        if (cutoff != null) Progress.deleteWhere { Progress.updatedAt lessEq cutoff }
        Unit
    }
    data class EpRow(val positionMs: Long, val durationMs: Long, val finished: Boolean, val at: Long = 0)
    fun epKey(ext: String, data: String) = Utils.sha256("$ext|$data").take(32)
    fun saveEpProgress(ext: String, data: String, pos: Long, dur: Long, finished: Boolean) = tx {
        val k = epKey(ext, data)
        EpProgress.deleteWhere { EpProgress.key eq k }
        EpProgress.insert { it[key] = k; it[positionMs] = pos; it[durationMs] = dur; it[EpProgress.finished] = finished; it[updatedAt] = System.currentTimeMillis() }
        val cutoff = EpProgress.select(EpProgress.updatedAt).orderBy(EpProgress.updatedAt, SortOrder.DESC).limit(1, 4000).firstOrNull()?.get(EpProgress.updatedAt)
        if (cutoff != null) EpProgress.deleteWhere { EpProgress.updatedAt lessEq cutoff }
        Unit
    }
    fun epProgress(ext: String, data: String): EpRow? = tx {
        EpProgress.selectAll().where { EpProgress.key eq epKey(ext, data) }.firstOrNull()?.let { EpRow(it[EpProgress.positionMs], it[EpProgress.durationMs], it[EpProgress.finished], it[EpProgress.updatedAt]) }
    }
    // ---------- watch later ----------
    data class WatchRow(val key: String, val title: String, val poster: String?, val kind: String, val payload: String, val addedAt: Long)
    fun watchLaterList(): List<WatchRow> = tx {
        WatchLater.selectAll().orderBy(WatchLater.addedAt, SortOrder.DESC).limit(500).map {
            WatchRow(it[WatchLater.key], it[WatchLater.title], it[WatchLater.poster], it[WatchLater.kind], it[WatchLater.payload], it[WatchLater.addedAt])
        }
    }
    fun watchLaterAdd(r: WatchRow) = tx {
        WatchLater.deleteWhere { WatchLater.key eq r.key }
        WatchLater.insert {
            it[key] = r.key; it[title] = r.title.take(300); it[poster] = r.poster?.takeIf { p -> p.length < 6000 }
            it[kind] = r.kind.take(16); it[payload] = r.payload.take(60_000); it[addedAt] = r.addedAt
        }
        Unit
    }
    fun watchLaterRemove(key: String) = tx { WatchLater.deleteWhere { WatchLater.key eq key }; Unit }

    fun deleteProgress(key: String) = tx { Progress.deleteWhere { Progress.key eq key }; Unit }
    fun clearProgress() = tx { Progress.deleteAll(); Unit }
}
