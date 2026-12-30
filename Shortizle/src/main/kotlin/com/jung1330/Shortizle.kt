// ! StreamTest - Shortizle Eklentisi | Jung1330

package com.jung1330

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import java.net.URLEncoder

class Shortizle : MainAPI() {
    override var mainUrl              = "https://shortizle.net"
    private val initialMainUrl = mainUrl
    override var name                 = "Shortizle"
    override val hasMainPage          = true
    override var lang                 = "tr"
    override val hasQuickSearch       = true
    override val supportedTypes       = setOf(TvType.TvSeries, TvType.AsianDrama)

    override val mainPage = mainPageOf(
        "$mainUrl/yeni-diziler/"        to "Yeni Çıkanlar",
        "$mainUrl/trend-diziler/"       to "Trendler",
        "$mainUrl/en-cok-izlenenler/"   to "Popüler",
        "$mainUrl/tum-diziler/"         to "Tüm Diziler",
        "$mainUrl/tur/intikam/"         to "İntikam",
        "$mainUrl/tur/milyarder-ceo/"   to "Milyarder & CEO",
        "$mainUrl/tur/ask/"             to "Aşk",
        "$mainUrl/tur/fantastik/"       to "Fantastik",
        "$mainUrl/tur/aksiyon/"         to "Aksiyon"
    )

    private val mediaUrlRegex = Regex("""https?://[^\s"'<>\\]+\.(?:mp4|m3u8)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)
    private val subUrlRegex   = Regex("""https?://[^\s"'<>\\]+\.(?:vtt|srt)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)

    private fun parseCards(doc: Document): List<SearchResponse> {
        val seen = LinkedHashSet<String>()
        val out = mutableListOf<SearchResponse>()

        doc.select("article.dc").forEach { card ->
            val link = card.selectFirst("a.dc-img[href], a[href]") ?: return@forEach
            val href = fixUrlNull(link.attr("href")) ?: return@forEach
            if (!seen.add(href)) return@forEach

            val img = card.selectFirst("img")
            val title = card.selectFirst("h2, h3, .dc-title, .dc-name")?.text()?.trim().orEmpty()
                .ifBlank { img?.attr("alt")?.trim().orEmpty() }
                .ifBlank { link.attr("title").trim() }
            if (title.isBlank()) return@forEach

            val rawPoster = img?.attr("data-src")?.ifBlank { null } ?: img?.attr("src")
            val poster = fixUrlNull(rawPoster)?.takeIf { !it.startsWith("data:") }

            out.add(
                newTvSeriesSearchResponse(title, href, TvType.AsianDrama) {
                    this.posterUrl = poster
                }
            )
        }

        // Fallback: ItemList JSON-LD
        if (out.isEmpty()) {
            doc.select("script[type='application/ld+json']").forEach { sc ->
                val obj = runCatching { JSONObject(sc.data().trim()) }.getOrNull() ?: return@forEach
                val items = obj.optJSONObject("mainEntity")?.optJSONArray("itemListElement") ?: return@forEach
                for (i in 0 until items.length()) {
                    val el = items.optJSONObject(i) ?: continue
                    val href = fixUrlNull(el.optString("url")) ?: continue
                    val title = el.optString("name").trim()
                    if (title.isBlank() || !seen.add(href)) continue
                    out.add(newTvSeriesSearchResponse(title, href, TvType.AsianDrama))
                }
            }
        }

        return out
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        DomainConfig.sync(this, "Shortizle")
        val request = request.copy(data = DomainConfig.rewrite(request.data, initialMainUrl, mainUrl))
        val targetUrl = if (page <= 1) {
            request.data
        } else {
            "${request.data.trimEnd('/')}/sayfa/$page/"
        }
        val doc = app.get(targetUrl, referer = "$mainUrl/").document
        val items = parseCards(doc)
        val hasNext = doc.selectFirst("a[rel=next], a[href*='/sayfa/${page + 1}/']") != null
        return newHomePageResponse(request.name, items, hasNext = hasNext)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> {
        DomainConfig.sync(this, "Shortizle")
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        val doc = runCatching {
            app.get("$mainUrl/arama/?q=$encoded", referer = "$mainUrl/").document
        }.getOrNull() ?: return emptyList()
        return parseCards(doc)
    }

    override suspend fun load(url: String): LoadResponse? {
        DomainConfig.sync(this, "Shortizle")
        val url = DomainConfig.rewrite(url, initialMainUrl, mainUrl)
        val doc = app.get(url, referer = "$mainUrl/").document

        var ldSeries: JSONObject? = null
        doc.select("script[type='application/ld+json']").forEach { sc ->
            if (ldSeries != null) return@forEach
            val raw = sc.data().trim()
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            if (obj?.optString("@type").equals("TVSeries", ignoreCase = true)) {
                ldSeries = obj
            }
        }

        val title = ldSeries?.optString("name")?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property='og:title']")?.attr("content")?.trim()
            ?: return null

        val poster = fixUrlNull(
            ldSeries?.optString("image")?.takeIf { it.isNotBlank() }
                ?: doc.selectFirst("meta[property='og:image']")?.attr("content")
        )
        val plot = ldSeries?.optString("description")?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[name='description']")?.attr("content")?.trim()

        val tags = mutableListOf<String>()
        val genreNode = ldSeries?.opt("genre")
        when (genreNode) {
            is JSONArray -> {
                for (i in 0 until genreNode.length()) {
                    genreNode.optString(i).trim().takeIf { it.isNotBlank() }?.let { tags.add(it) }
                }
            }
            is String -> if (genreNode.isNotBlank()) tags.add(genreNode.trim())
        }

        val episodes = mutableListOf<Episode>()
        val seenEp = LinkedHashSet<String>()

        val epArr = ldSeries?.optJSONArray("episode")
        if (epArr != null && epArr.length() > 0) {
            for (i in 0 until epArr.length()) {
                val epObj = epArr.optJSONObject(i) ?: continue
                val epUrl = fixUrlNull(epObj.optString("url")) ?: continue
                if (!seenEp.add(epUrl)) continue
                val epNum = epObj.optInt("episodeNumber", i + 1)
                val seasonNum = epObj.optJSONObject("partOfSeason")?.optInt("seasonNumber", 1) ?: 1
                val epName = epObj.optString("name").trim().ifBlank { "Bölüm $epNum" }
                episodes.add(
                    newEpisode(epUrl) {
                        this.name    = epName
                        this.season  = seasonNum
                        this.episode = epNum
                    }
                )
            }
        }

        if (episodes.isEmpty()) {
            val basePath = url.trimEnd('/')
            doc.select("a[href^='$basePath/'], a[href]").forEach { a ->
                val epUrl = fixUrlNull(a.attr("href")) ?: return@forEach
                val m = Regex("""^${Regex.escape(basePath)}/(\d+)/?$""").find(epUrl) ?: return@forEach
                val epNum = m.groupValues[1].toIntOrNull() ?: return@forEach
                if (!seenEp.add(epUrl)) return@forEach
                episodes.add(
                    newEpisode(epUrl) {
                        this.name    = "Bölüm $epNum"
                        this.season  = 1
                        this.episode = epNum
                    }
                )
            }
        }

        if (episodes.isEmpty()) {
            episodes.add(
                newEpisode(url) {
                    this.name    = "Bölüm 1"
                    this.season  = 1
                    this.episode = 1
                }
            )
        }

        return newTvSeriesLoadResponse(
            title,
            url,
            TvType.AsianDrama,
            episodes.sortedWith(compareBy({ it.season ?: 1 }, { it.episode ?: 0 }))
        ) {
            this.posterUrl = poster
            this.plot      = plot
            this.tags      = tags.distinct()
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        DomainConfig.sync(this, "Shortizle")
        val data = DomainConfig.rewrite(data, initialMainUrl, mainUrl)
        val html = runCatching { app.get(data, referer = "$mainUrl/").text }.getOrNull().orEmpty()
        val reqHeaders = mapOf("Referer" to "$mainUrl/", "Origin" to mainUrl)

        val seenSubs = LinkedHashSet<String>()
        subUrlRegex.findAll(html).forEach { m ->
            val subUrl = m.value.replace("\\/", "/")
            if (seenSubs.add(subUrl)) {
                subtitleCallback.invoke(newSubtitleFile("Türkçe", subUrl))
            }
        }

        val candidates = LinkedHashSet<String>()
        mediaUrlRegex.findAll(html).forEach { m ->
            val u = m.value.replace("\\/", "/")
            if (!u.contains("poster", ignoreCase = true)) {
                candidates.add(u)
            }
        }

        // Fallback: direct /<slug>/<ep>.mp4 endpoint on shortizle.net
        val trimmedData = data.trimEnd('/')
        if (Regex("""/\d+$""").containsMatchIn(trimmedData)) {
            candidates.add("$trimmedData.mp4")
        }

        var emitted = false
        for ((idx, mediaUrl) in candidates.withIndex()) {
            val label = if (candidates.size > 1) "$name #${idx + 1}" else name
            if (mediaUrl.contains(".m3u8", ignoreCase = true)) {
                val generated = runCatching {
                    M3u8Helper.generateM3u8(name, mediaUrl, "$mainUrl/", headers = reqHeaders)
                }.getOrNull().orEmpty()
                if (generated.isNotEmpty()) {
                    generated.forEach(callback)
                    emitted = true
                } else {
                    callback.invoke(
                        newExtractorLink(name, label, mediaUrl, ExtractorLinkType.M3U8) {
                            this.referer = "$mainUrl/"
                            this.headers = reqHeaders
                            this.quality = Qualities.P1080.value
                        }
                    )
                    emitted = true
                }
            } else {
                callback.invoke(
                    newExtractorLink(name, label, mediaUrl, ExtractorLinkType.VIDEO) {
                        this.referer = "$mainUrl/"
                        this.headers = reqHeaders
                        this.quality = Qualities.P1080.value
                    }
                )
                emitted = true
            }
        }

        if (!emitted) {
            Log.e("Shortizle", "Video linki bulunamadı: $data")
        }
        return emitted
    }
}
