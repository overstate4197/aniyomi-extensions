package eu.kanade.tachiyomi.animeextension.all.xasiat

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Element

/**
 * Xasiat (www.xasiat.com) — KVS-based Asian tube.
 *
 * URL layout (Japanese locale):
 *  - video page: /ja/videos/<id>/<slug>/
 *  - latest:     /ja/latest-updates/ then /ja/latest-updates/<page>/
 *  - popular:    /ja/most-popular/ then /ja/most-popular/<page>/
 *  - search:     /ja/search/<query>/ then /ja/search/<query>/?from_videos=<page>
 *  - embed page: /ja/embed/<id> (same KVS player config as the video page)
 *
 * KVS file URLs (flashvars video_url / the Download links) answer 403
 * over HTTP/1.1 — the protocol the player uses — but respond fine over
 * HTTP/2 (OkHttp). So each file URL is first requested via OkHttp with
 * redirects disabled, and the redirect Location (the CDN URL) is what
 * gets handed to the player. (Same approach as the Rule34Video
 * extension, another KVS site.)
 *
 * The site sits behind Cloudflare with IP-based blocking, so requests
 * only succeed from residential IPs (e.g. the user's phone).
 */
class Xasiat : AnimeHttpSource() {

    override val name = "Xasiat"

    override val baseUrl = "https://www.xasiat.com"

    override val lang = "all"

    override val supportsLatest = true

    private val noRedirectClient by lazy {
        client.newBuilder().followRedirects(false).build()
    }

    // ============================== Listing ==============================

    override fun popularAnimeRequest(page: Int): Request = GET(
        if (page <= 1) "$baseUrl/ja/most-popular/" else "$baseUrl/ja/most-popular/$page/",
        headers,
    )

    override fun popularAnimeParse(response: Response): AnimesPage = parseListing(response)

    override fun latestUpdatesRequest(page: Int): Request = GET(
        if (page <= 1) "$baseUrl/ja/latest-updates/" else "$baseUrl/ja/latest-updates/$page/",
        headers,
    )

    override fun latestUpdatesParse(response: Response): AnimesPage = parseListing(response)

    private fun parseListing(response: Response): AnimesPage {
        val document = response.asJsoup()
        val seen = mutableSetOf<String>()
        val anime = mutableListOf<SAnime>()

        fun addItem(href: String, title: String, thumb: String?) {
            val videoId = VIDEO_ID_REGEX.find(href)?.groupValues?.get(1) ?: return
            if (!seen.add(videoId)) return
            if (title.isBlank() && thumb == null) return
            anime += SAnime.create().apply {
                setUrlWithoutDomain(href)
                this.title = title.ifBlank { "Video $videoId" }
                thumbnail_url = thumb
            }
        }

        // KVS cards first (div.item), then a generic anchor fallback.
        document.select("div.item").forEach { item ->
            val link = item.selectFirst("a[href*=/videos/]") ?: return@forEach
            addItem(
                link.attr("abs:href"),
                link.attr("title").ifBlank { link.text().trim() },
                thumbFrom(item),
            )
        }
        if (anime.isEmpty()) {
            document.select("a[href*=/videos/]").forEach { anchor ->
                addItem(
                    anchor.attr("abs:href"),
                    anchor.attr("title").ifBlank {
                        anchor.selectFirst("img")?.attr("alt") ?: anchor.text().trim()
                    },
                    thumbFrom(anchor),
                )
            }
        }

        val requestUrl = response.request.url
        val currentPage = requestUrl.queryParameter("from_videos")?.toIntOrNull()
            ?: requestUrl.queryParameter("from")?.toIntOrNull()
            ?: PAGE_NUM_REGEX.find(requestUrl.encodedPath)
                ?.groupValues?.get(1)?.toIntOrNull()
            ?: 1
        // Pagination markup differs per section: latest/popular use real
        // /<page>/ links, search reloads in place (href="#search"). Accept
        // a "next" anchor or a higher page number, scoped to section links.
        val hasNext = document.select("a[href]").any { anchor ->
            val href = anchor.attr("abs:href")
            val inSection = href.contains("latest-updates") ||
                href.contains("most-popular") || href.contains("top-rated") ||
                href.contains("search") || href.contains("categories")
            if (!inSection) return@any false
            val text = anchor.text().trim()
            text == "次へ" || text.equals("next", ignoreCase = true) ||
                (text.toIntOrNull() ?: 0) > currentPage ||
                href.contains("/${currentPage + 1}/")
        }
        return AnimesPage(anime, hasNext)
    }

    /** KVS thumbnails are lazy-loaded: the real URL is in data-original /
     *  data-src / srcset, while `src` often holds a placeholder. */
    private fun thumbFrom(container: Element): String? {
        val img = container.selectFirst("img") ?: return null
        val candidates = listOf(
            img.attr("abs:data-original"),
            img.attr("abs:data-src"),
            img.attr("abs:srcset").substringBefore(",").substringBefore(" ")
                .trim(),
            img.attr("abs:src"),
        )
        return candidates.firstOrNull { url ->
            url.startsWith("http") &&
                !url.contains("lazy") && !url.contains("placeholder") &&
                !url.contains("blank.") && !url.contains("no-image")
        }
    }

    // ============================== Search ==============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        // A selected category browses that category instead of searching.
        val category = filters.filterIsInstance<CategoryFilter>().firstOrNull()
        val slug = category?.slug().orEmpty()
        if (slug.isNotEmpty()) {
            val url = "$baseUrl/ja/categories/$slug/" +
                if (page > 1) "?from=$page" else ""
            return GET(url, headers)
        }
        if (query.isBlank()) {
            // Keyword-less browsing with the sort filter: KVS period
            // rankings are real via ?sort_by= (verified 2026-11-30:
            // video_viewed_today/week/month and rating_today each
            // return sets disjoint from the all-time lists).
            val sort = filters.filterIsInstance<SortFilter>().firstOrNull()
            val section = sort?.section() ?: "latest-updates"
            val sortBy = sort?.sortBy().orEmpty()
            val url = StringBuilder("$baseUrl/ja/$section/")
            if (page > 1) url.append("$page/")
            if (sortBy.isNotEmpty()) url.append("?sort_by=$sortBy")
            return GET(url.toString(), headers)
        }
        // KVS search: /ja/search/<query>/ with spaces as "-"; paging is
        // ?from_videos=<page> (the /<page>/ path form 404s — verified).
        val builder = baseUrl.toHttpUrl().newBuilder()
            .addPathSegment("ja")
            .addPathSegment("search")
            .addPathSegment(query.trim().replace(Regex("\\s+"), "-"))
            .addPathSegment("")
        if (page > 1) builder.addQueryParameter("from_videos", page.toString())
        return GET(builder.build().toString(), headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseListing(response)

    override fun getFilterList(): AnimeFilterList =
        AnimeFilterList(CategoryFilter(), SortFilter())

    private class SortFilter : AnimeFilter.Select<String>(
        "並び替え（キーワードなし時）",
        arrayOf(
            "最新", "人気・全期間", "人気・今日", "人気・今週", "人気・今月",
            "高評価・全期間", "高評価・今日",
        ),
    ) {
        fun section(): String = arrayOf(
            "latest-updates", "most-popular", "most-popular", "most-popular",
            "most-popular", "top-rated", "top-rated",
        )[state]

        fun sortBy(): String = arrayOf(
            "", "", "video_viewed_today", "video_viewed_week",
            "video_viewed_month", "", "rating_today",
        )[state]
    }

    private class CategoryFilter : AnimeFilter.Select<String>(
        "カテゴリ",
        CATEGORIES.map { it.first }.toTypedArray(),
    ) {
        fun slug(): String = CATEGORIES[state].second
    }

    // ============================== Details ==============================

    override fun animeDetailsParse(response: Response): SAnime {
        val document = response.asJsoup()
        val html = document.html()
        return SAnime.create().apply {
            title = document.selectFirst("h1")?.text()?.trim()
                ?: document.selectFirst("meta[property=og:title]")?.attr("content")
                    ?.substringBefore("|")?.trim()
                ?: ""
            // NOTE: no thumbnail_url here on purpose. KVS og:image is a
            // different screenshot from the listing card image, so setting
            // it made the cover change when opening the details screen.
            // Leaving it unset keeps the listing thumbnail.
            description = document.selectFirst(".video-info .desc, .desc, .info .text")
                ?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: document.selectFirst("meta[name=description]")?.attr("content")
                    ?.trim()?.takeIf { it.isNotBlank() }
            val tags = FLASHVAR_TAGS_REGEX.find(html)?.groupValues?.get(1).orEmpty()
            val categories = FLASHVAR_CATEGORIES_REGEX.find(html)
                ?.groupValues?.get(1).orEmpty()
            genre = (categories.split(",") + tags.split(","))
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinct()
                .joinToString(", ")
                .takeIf { it.isNotBlank() }
                ?: document.select("a[href*=/tags/], a[href*=/categories/]")
                    .map { it.text().trim() }
                    .filter { it.isNotBlank() }
                    .distinct()
                    .joinToString(", ")
                    .takeIf { it.isNotBlank() }
            status = SAnime.COMPLETED
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListParse(response: Response): List<SEpisode> {
        val path = response.request.url.encodedPath
        return listOf(
            SEpisode.create().apply {
                name = "Video"
                episode_number = 1f
                url = path
            },
        )
    }

    // ============================== Videos ==============================

    override fun videoListRequest(episode: SEpisode): Request =
        GET(baseUrl + episode.url, headers)

    override fun videoListParse(response: Response): List<Video> {
        val pageUrl = response.request.url.toString()
        val html = response.body.string()
        var candidates = collectCandidates(html)
        if (candidates.isEmpty()) {
            // The embed page carries the same KVS player config.
            val videoId = VIDEO_ID_REGEX.find(pageUrl)?.groupValues?.get(1)
            if (videoId != null) {
                runCatching {
                    val embedUrl = "$baseUrl/ja/embed/$videoId"
                    val embedResponse = client.newCall(GET(embedUrl, headers)).execute()
                    candidates = collectCandidates(embedResponse.body.string())
                }
            }
        }
        val videoHeaders = playbackHeaders(pageUrl)
        return candidates.mapNotNull { (fileUrl, label) ->
            val resolved = resolveFileUrl(fileUrl, videoHeaders) ?: return@mapNotNull null
            Video(resolved, label, resolved, videoHeaders)
        }
    }

    /** Candidate KVS file URLs with quality labels, best first. */
    private fun collectCandidates(html: String): List<Pair<String, String>> {
        if (html.isBlank()) return emptyList()
        val found = linkedMapOf<String, String>()
        fun add(rawUrl: String, label: String) {
            val url = rawUrl.replace("\\/", "/").trim().trim('"', '\'')
            if (!url.startsWith("http")) return
            if (!url.contains("/get_file/") && !url.contains(".mp4")) return
            if (url.contains("videos_screenshots")) return
            val height = HEIGHT_REGEX.find(url)?.groupValues?.get(1)?.toIntOrNull()
            val resolvedLabel = label.trim().ifBlank {
                if (height != null) "${height}p" else "Video"
            }
            if (!found.containsKey(url)) found[url] = resolvedLabel
        }
        // 1) The page's Download links (label carries the quality text).
        val document = org.jsoup.Jsoup.parse(html)
        document.select("div.label:contains(Download) ~ a.tag_item, a.tag_item[href*=/get_file/]")
            .forEach { element ->
                add(element.attr("abs:href"), element.text().substringAfter(" "))
            }
        // 2) flashvars: video_url / video_alt_url (+ their _text labels).
        VIDEO_URL_REGEX.find(html)?.let {
            add(it.groupValues[1], FLASHVAR_MAIN_TEXT_REGEX.find(html)?.groupValues?.get(1).orEmpty())
        }
        VIDEO_ALT_URL_REGEX.find(html)?.let {
            add(it.groupValues[1], FLASHVAR_ALT_TEXT_REGEX.find(html)?.groupValues?.get(1).orEmpty())
        }
        // 3) Any other get_file URL in the page.
        GET_FILE_REGEX.findAll(html).forEach { add(it.value, "") }
        return found.entries
            .sortedByDescending { HEIGHT_REGEX.find(it.key)?.groupValues?.get(1)?.toIntOrNull() ?: 0 }
            .map { it.key to it.value }
    }

    /** Headers for both the resolve request and the player: the session
     *  cookies matter to KVS, and the player cannot use the cookie jar. */
    private fun playbackHeaders(pageUrl: String): Headers {
        val cookies = runCatching {
            client.cookieJar.loadForRequest(pageUrl.toHttpUrl())
                .joinToString("; ") { "${it.name}=${it.value}" }
        }.getOrElse { "" }
        return headers.newBuilder()
            .set("Referer", pageUrl)
            .apply { if (cookies.isNotBlank()) set("Cookie", cookies) }
            .build()
    }

    /** KVS file URLs 403 over HTTP/1.1; resolve the redirect target via
     *  OkHttp (HTTP/2) and hand the CDN URL to the player instead. */
    private fun resolveFileUrl(fileUrl: String, videoHeaders: Headers): String? {
        return runCatching {
            noRedirectClient.newCall(GET(fileUrl, videoHeaders)).execute().use { resp ->
                resp.header("Location") ?: fileUrl.takeIf { resp.isSuccessful }
            }
        }.getOrNull()
    }

    companion object {
        private val VIDEO_ID_REGEX = Regex("""/videos/(\d+)/""")
        private val PAGE_NUM_REGEX = Regex("""/(\d+)/$""")
        private val HEIGHT_REGEX = Regex("""(\d{3,4})p""")
        private val GET_FILE_REGEX = Regex("""https?://[^"'\s<>]+/get_file/[^"'\s<>]+""")
        private val VIDEO_URL_REGEX = Regex("""video_url:\s*'([^']+)'""")
        private val VIDEO_ALT_URL_REGEX = Regex("""video_alt_url:\s*'([^']+)'""")
        private val FLASHVAR_MAIN_TEXT_REGEX = Regex("""video_url_text:\s*'([^']*)'""")
        private val FLASHVAR_ALT_TEXT_REGEX = Regex("""video_alt_url_text:\s*'([^']*)'""")
        private val FLASHVAR_TAGS_REGEX = Regex("""video_tags:\s*'([^']*)'""")
        private val FLASHVAR_CATEGORIES_REGEX = Regex("""video_categories:\s*'([^']*)'""")

        // From https://www.xasiat.com/ja/categories/ (verified 2026-11-29).
        private val CATEGORIES = listOf(
            "指定なし" to "",
            "グラビアアイドル" to "gravure-idols",
            "アマチュア" to "amateur3",
            "日本AV無修正" to "jav-uncensored",
            "東南アジア" to "southeast-asia",
            "西洋の女の子" to "western-girls",
            "中国と台湾" to "china-taiwan",
            "大韓民国" to "korea",
            "日本AV素人" to "jav-amateur",
            "日本AVとAV女優" to "jav",
            "Cosplay" to "cosplay",
            "日本AV軟調色情" to "jav-softcore",
            "4K 日本AV" to "jav-4k",
        )
    }
}
