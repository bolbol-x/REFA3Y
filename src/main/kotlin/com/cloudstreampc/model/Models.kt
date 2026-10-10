package com.cloudstreampc.model

import kotlinx.serialization.Serializable

@Serializable data class Item(val name: String, val url: String, val type: String? = null, val poster: String? = null, val year: Int? = null)
@Serializable data class Section(val title: String, val items: List<Item>)

@Serializable data class HomeProvider(
    val provider: String, val internalName: String, val language: String,
    val sections: List<Section>? = null, val error: String? = null
)
@Serializable data class SearchGroup(
    val provider: String, val internalName: String, val language: String,
    val items: List<Item> = emptyList(), val error: String? = null
)
@Serializable data class Episode(
    val name: String, val data: String, val episode: Int? = null, val season: Int? = null, val poster: String? = null
)
@Serializable data class LoadResult(
    val title: String, val description: String? = null, val poster: String? = null, val year: Int? = null,
    val type: String? = null, val episodes: List<Episode> = emptyList(),
    val provider: String = "", val internalName: String = "", val url: String = ""
)
/** A raw link as returned by an extension. */
@Serializable data class RawLink(val url: String, val quality: String? = null, val name: String? = null, val headers: Map<String, String> = emptyMap())
/** A link as served to the browser. [url] is what the <video> should load (maybe proxied). */
@Serializable data class Link(
    val url: String, val direct: String, val quality: String? = null, val name: String? = null,
    val type: String, val proxied: Boolean, val headers: Map<String, String> = emptyMap()
)

@Serializable data class FilterDto(val id: String, val label: String)

@Serializable data class ExtensionDto(
    val id: Int, val repoId: Int? = null, val internalName: String, val name: String, val url: String,
    val language: String, val types: List<String>, val tvTypes: List<String>,
    val iconUrl: String? = null, val description: String? = null, val version: String? = null,
    val isJs: Boolean, val builtin: Boolean, val enabled: Boolean, val supported: Boolean,
    val status: String, val repoName: String? = null
)
@Serializable data class RepoDto(
    val id: Int, val name: String, val url: String, val enabled: Boolean, val lastUpdated: Long,
    val extensionCount: Int, val jsCount: Int, val lastError: String? = null
)
@Serializable data class HistoryDto(
    val id: Int, val kind: String, val extName: String? = null, val extInternal: String? = null,
    val title: String, val url: String? = null, val poster: String? = null, val createdAt: Long
)
@Serializable data class ExtCounts(val total: Int, val runnable: Int, val enabledRunnable: Int)
@Serializable data class StatusDto(
    val ok: Boolean = true, val app: String, val version: String, val ip: String, val port: Int,
    val localUrl: String, val lanUrl: String, val pinRequired: Boolean, val repos: Int,
    val extensions: ExtCounts, val proxyAll: Boolean, val mdns: Boolean
)
