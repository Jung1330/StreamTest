// ! StreamTest - MyAsianTV (EN) Eklentisi | Jung1330

package com.jung1330

import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Document
import java.net.URI
import java.net.URLEncoder

class Myasiantv : MainAPI() {
    override var mainUrl              = "https://myasiantv.here"
    private val initialMainUrl = mainUrl
    override var name                 = "MyAsianTV (EN)"
    override val hasMainPage          = true
    override var lang                 = "en"
    override val hasQuickSearch       = false
    override val supportedTypes       = setOf(TvType.AsianDrama, TvType.TvSeries, TvType.Movie)

    override val mainPage = mainPageOf(
        "$mainUrl/drama-10.html" to "Asian Dramas (Eng Sub)",
        "$mainUrl/movies-2.html" to "Asian Movies (Eng Sub)",
        "$mainUrl/"              to "Recent Episodes"
    )

    private val epNumRegex    = Regex("""-ep-(\d+)""", RegexOption.IGNORE_CASE)
    private val packedRegex   = Regex("""(?s)eval\(function\(p,a,c,k,e,[dr]\)\{.*?\}\s*\('.*?',\s*\d+,\s*\d+,\s*'.*?'\.split\('\|'\)\s*(?:,\s*0\s*,\s*\{\s*\}\s*)?\)\)""")
    private val m3u8FileRegex = Regex("""["']?file["']?\s*:\s*["'](https?://[^"']+\.m3u8[^"']*)["']""", RegexOption.IGNORE_CASE)
    private val trackObjRegex = Regex("""\{[^{}]*?["']?file["']?\s*:\s*["']([^"']+\.(?:vtt|srt)(?:\?[^"']*)?)["'][^{}]*\}""", RegexOption.IGNORE_CASE)

    // Fallback cipher parameters from player.js (also dynamically refreshed from player.js)
    @Volatile
    private var cachedCipherKey: ByteArray? = null

    private val fallbackP = intArrayOf(
        140, 69, 81, 94, 56, 20, 193, 209, 156, 211, 111, 97, 3, 16, 55, 160,
        226, 163, 190, 106, 103, 11, 78, 223, 199, 217, 136, 131, 98, 119, 7, 2
    )
    private val fallbackQ = 229

    private fun buildCipherKey(p: IntArray, q: Int): ByteArray {
        return ByteArray(p.size) { i -> (p[i] xor ((q + i * 29) and 0xFF)).toByte() }
    }

    private suspend fun getCipherKey(doc: Document, pageUrl: String): ByteArray {
        cachedCipherKey?.let { return it }
        val scriptSrc = doc.selectFirst("script[src*='player.js']")?.attr("src")
        if (!scriptSrc.isNullOrBlank()) {
            val jsUrl = resolveRelativeUrl(pageUrl, scriptSrc)
            val js = runCatching { app.get(jsUrl, headers = mapOf("Referer" to "$mainUrl/")).text }.getOrNull()
            if (!js.isNullOrBlank()) {
                val pMatch = Regex("""_p\s*=\s*\[([\d,\s]+)\]""").find(js)
                val qMatch = Regex("""_q\s*=\s*(\d+)""").find(js)
                if (pMatch != null && qMatch != null) {
                    val pArr = pMatch.groupValues[1].split(",").mapNotNull { it.trim().toIntOrNull() }.toIntArray()
                    val qVal = qMatch.groupValues[1].toIntOrNull()
                    if (pArr.isNotEmpty() && qVal != null) {
                        val key = buildCipherKey(pArr, qVal)
                        cachedCipherKey = key
                        return key
                    }
                }
            }
        }
        return buildCipherKey(fallbackP, fallbackQ)
    }

    private fun decodeDataE(encoded: String, key: ByteArray): String? {
        return try {
            var s = encoded.trim().replace('-', '+').replace('_', '/')
            while (s.length % 4 != 0) s += "="
            val a = Base64.decode(s, Base64.DEFAULT)
            if (a.size < 6 || (a[0].toInt() and 0xFF) != 1) return null

            val seed = ByteArray(key.size + 4)
            System.arraycopy(key, 0, seed, 0, key.size)
            System.arraycopy(a, 1, seed, key.size, 4)

            var x: Long = 2166136261L
            for (b in seed) {
                x = x xor (b.toLong() and 0xFFL)
                x = (x * 16777619L) and 0xFFFFFFFFL
            }
            if (x == 0L) x = 2654435769L

            val out = ByteArray(a.size - 5)
            for (i in out.indices) {
                x = (x xor ((x shl 13) and 0xFFFFFFFFL)) and 0xFFFFFFFFL
                x = (x xor (x ushr 17)) and 0xFFFFFFFFL
                x = (x xor ((x shl 5) and 0xFFFFFFFFL)) and 0xFFFFFFFFL
                out[i] = ((a[i + 5].toInt() and 0xFF) xor (x.toInt() and 0xFF)).toByte()
            }
            val url = String(out, Charsets.UTF_8).trim()
            if (url.startsWith("http://") || url.startsWith("https://")) url else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun cleanTitle(raw: String): String {
        return raw
            .replace(Regex("""\s+Episode\s+\d+.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\(\d{4}\)"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun parseItems(doc: Document, pageUrl: String): List<SearchResponse> {
        val seen = LinkedHashSet<String>()
        val out = mutableListOf<SearchResponse>()

        doc.select("ul.items > li").forEach { li ->
            val linkEl = li.selectFirst("h2 a[href], a[href]") ?: return@forEach
            val rawHref = linkEl.attr("href").trim()
            if (rawHref.isBlank()) return@forEach
            val href = resolveRelativeUrl(pageUrl, rawHref)
            if (!seen.add(href)) return@forEach

            val rawTitle = li.selectFirst("h2 a")?.text()?.trim().orEmpty()
                .ifBlank { linkEl.attr("title").trim() }
                .ifBlank { li.selectFirst("img")?.attr("alt")?.trim().orEmpty() }
            val year = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val title = cleanTitle(rawTitle)
            if (title.isBlank()) return@forEach

            val img = li.selectFirst("img")
            val rawPoster = img?.attr("data-src")?.ifBlank { null } ?: img?.attr("src")
            val poster = rawPoster?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
                ?.let { resolveRelativeUrl(pageUrl, it) }
            val isMovie = !href.contains("/series/") && (pageUrl.contains("/movies-2") || href.contains("-movie"))

            if (isMovie) {
                out.add(
                    newMovieSearchResponse(title, href, TvType.Movie) {
                        this.posterUrl = poster
                        this.year      = year
                    }
                )
            } else {
                out.add(
                    newTvSeriesSearchResponse(title, href, TvType.AsianDrama) {
                        this.posterUrl = poster
                        this.year      = year
                    }
                )
            }
        }

        if (out.isEmpty()) {
            doc.select("div.row h3 a[href]").forEach { a ->
                val rawHref = a.attr("href").trim()
                if (rawHref.isBlank()) return@forEach
                val href = resolveRelativeUrl(pageUrl, rawHref)
                if (!seen.add(href)) return@forEach
                val rawTitle = a.text().trim()
                val year = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
                val title = cleanTitle(rawTitle)
                if (title.isBlank()) return@forEach

                out.add(
                    newTvSeriesSearchResponse(title, href, TvType.AsianDrama) {
                        this.year = year
                    }
                )
            }
        }

        return out
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        DomainConfig.sync(this, "Myasiantv")
        val request = request.copy(data = DomainConfig.rewrite(request.data, initialMainUrl, mainUrl))
        val url = if (page <= 1) {
            request.data
        } else if (request.data.endsWith(".html")) {
            "${request.data.removeSuffix(".html")}/page/$page.html"
        } else {
            "${request.data.trimEnd('/')}/page/$page.html"
        }
        val doc = app.get(url).document
        val items = parseItems(doc, url)
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        DomainConfig.sync(this, "Myasiantv")
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val searchUrl = "$mainUrl/?s=$encoded"
        val doc = try {
            app.get(searchUrl).document
        } catch (t: Throwable) {
            Log.e("MyAsianTV", "Search error: ${t.message}")
            return emptyList()
        }
        return parseItems(doc, searchUrl)
    }

    override suspend fun load(url: String): LoadResponse? {
        DomainConfig.sync(this, "Myasiantv")
        val url = DomainConfig.rewrite(url, initialMainUrl, mainUrl)
        var doc = app.get(url).document
        var targetUrl = url

        if (!url.contains("/series/")) {
            val rawSeries = doc.selectFirst("a[href*='series/']")?.attr("href")?.trim()
            val seriesLink = rawSeries?.takeIf { it.isNotBlank() }?.let { resolveRelativeUrl(url, it) }
            if (seriesLink != null) {
                val seriesDoc = runCatching { app.get(seriesLink).document }.getOrNull()
                if (seriesDoc != null) {
                    doc = seriesDoc
                    targetUrl = seriesLink
                }
            }
        }

        val rawTitle = doc.selectFirst("h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property='og:title']")?.attr("content")?.trim()
            ?: return null

        val year = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null

        val rawPoster = doc.selectFirst("div.movie img, div.left img, img.poster")?.attr("src")
            ?: doc.selectFirst("meta[property='og:image']")?.attr("content")
        val poster = rawPoster?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
            ?.let { resolveRelativeUrl(targetUrl, it) }
        val plot = doc.selectFirst("div.info p, div.description, meta[name='description']")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.text()
        }?.trim()

        val episodes = doc.select("ul.list-episode li a[href], a[href*='-ep-']").mapNotNull { a ->
            val rawEp = a.attr("href").trim()
            if (rawEp.isBlank()) return@mapNotNull null
            val epHref = resolveRelativeUrl(targetUrl, rawEp)
            if (!epHref.startsWith("$mainUrl/")) return@mapNotNull null
            val epNum = epNumRegex.find(epHref)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: return@mapNotNull null

            newEpisode(epHref) {
                this.name    = "Episode $epNum"
                this.season  = 1
                this.episode = epNum
            }
        }.distinctBy { it.episode }.sortedBy { it.episode }

        if (episodes.isEmpty()) {
            return newMovieLoadResponse(title, targetUrl, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot      = plot
                this.year      = year
            }
        }

        return newTvSeriesLoadResponse(title, targetUrl, TvType.AsianDrama, episodes) {
            this.posterUrl = poster
            this.plot      = plot
            this.year      = year
        }
    }

    private fun resolveRelativeUrl(baseUrl: String, target: String): String {
        val clean = target.replace("\\/", "/").trim()
        if (clean.startsWith("http://") || clean.startsWith("https://")) return clean
        if (clean.startsWith("//")) return "https:$clean"
        return runCatching { URI(baseUrl).resolve(clean).toString() }.getOrElse {
            val origin = Regex("""^https?://[^/]+""").find(baseUrl)?.value.orEmpty()
            if (clean.startsWith("/")) "$origin$clean" else "${baseUrl.substringBeforeLast("/")}/$clean"
        }
    }

    private suspend fun extractVidmoly(
        embedUrl: String,
        referer: String,
        seenSubs: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val res = runCatching {
            app.get(embedUrl, headers = mapOf("Referer" to referer))
        }.getOrNull() ?: return false

        val finalUrl = res.url.ifBlank { embedUrl }
        val candidates = buildList {
            add(res.text)
            packedRegex.findAll(res.text).forEach { block ->
                runCatching { JsUnpacker(block.value).unpack() }.getOrNull()?.let { add(it) }
            }
        }

        for (src in candidates) {
            trackObjRegex.findAll(src).forEach { m ->
                val obj = m.value
                if (obj.contains("thumbnails", ignoreCase = true)) return@forEach
                val subUrl = resolveRelativeUrl(finalUrl, m.groupValues[1])
                if (!seenSubs.add(subUrl)) return@forEach
                val lbl = Regex("""["']?label["']?\s*:\s*["']([^"']+)["']""").find(obj)?.groupValues?.get(1) ?: "English"
                subtitleCallback.invoke(newSubtitleFile(lbl, subUrl))
            }
        }

        val m3u8 = candidates.firstNotNullOfOrNull { src ->
            m3u8FileRegex.find(src)?.groupValues?.get(1)?.replace("\\/", "/")?.trim()
        } ?: return false

        val originRef = runCatching {
            val u = URI(finalUrl)
            "${u.scheme}://${u.host}/"
        }.getOrDefault("https://vidmoly.to/")

        val reqHeaders = mapOf("Referer" to originRef, "Origin" to originRef.trimEnd('/'))
        callback.invoke(
            newExtractorLink(
                source = "$name (VidMoly)",
                name   = "$name (VidMoly)",
                url    = m3u8,
                type   = ExtractorLinkType.M3U8
            ) {
                this.referer = originRef
                this.headers = reqHeaders
                this.quality = Qualities.P1080.value
            }
        )
        return true
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        DomainConfig.sync(this, "Myasiantv")
        val data = DomainConfig.rewrite(data, initialMainUrl, mainUrl)
        val doc = try {
            app.get(data).document
        } catch (t: Throwable) {
            Log.e("MyAsianTV", "Episode page failed: ${t.message}")
            return false
        }

        val rawEmbeds = LinkedHashSet<String>()

        // 1. Decode new obfuscated iframe[data-e] using player.js cipher
        val dataEElements = doc.select("iframe[data-e]")
        if (dataEElements.isNotEmpty()) {
            val key = getCipherKey(doc, data)
            dataEElements.forEach { el ->
                val enc = el.attr("data-e").trim()
                if (enc.isNotBlank()) {
                    decodeDataE(enc, key)?.let { rawEmbeds.add(it) }
                }
            }
        }

        // 2. Fallback: classic iframe[src], iframe[data-src], [data-video]
        doc.select("iframe[src], iframe[data-src], [data-video]").forEach { el ->
            val raw = el.attr("data-video").ifBlank { el.attr("src") }.ifBlank { el.attr("data-src") }.trim()
            if (raw.isBlank() || raw.contains("googletagmanager") || raw.contains("youtube.com")) return@forEach
            val fixed = resolveRelativeUrl(data, raw)
            if (fixed.startsWith("http")) rawEmbeds.add(fixed)
        }

        val serverUrls = LinkedHashSet<String>()
        for (fixed in rawEmbeds) {
            if (fixed.contains("zumivids.com/", ignoreCase = true)) {
                val zumiDoc = runCatching { app.get(fixed, headers = mapOf("Referer" to "$mainUrl/")).document }.getOrNull()
                zumiDoc?.select(".server-item[data-video], #embedvideo[data-src], iframe[src]")?.forEach { srv ->
                    val sUrl = srv.attr("data-video").ifBlank { srv.attr("data-src") }.ifBlank { srv.attr("src") }.trim()
                    if (sUrl.startsWith("http")) serverUrls.add(sUrl)
                }
            } else {
                serverUrls.add(fixed)
            }
        }

        val seenSubs = LinkedHashSet<String>()
        var emitted = false

        for (rawUrl in serverUrls) {
            if (rawUrl.contains("vidmoly", ignoreCase = true)) {
                if (extractVidmoly(rawUrl, "https://zumivids.com/", seenSubs, subtitleCallback, callback)) {
                    emitted = true
                    continue
                }
            }
            val normalized = rawUrl
                .replace("vidmoly.org", "vidmoly.to")
                .replace("vidmoly.biz", "vidmoly.to")
                .replace("mixdrop.top", "mixdrop.co")
            if (loadExtractor(normalized, "https://zumivids.com/", subtitleCallback, callback)) {
                emitted = true
            }
        }

        return emitted
    }
}
