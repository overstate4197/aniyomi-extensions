package eu.kanade.tachiyomi.animeextension.all.pimpbunny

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
 * PimpBunny (pimpbunny.com) — KVS-based tube, Japanese locale.
 *
 * URL layout (verified 2026-11-30 via a browser audit and a reader
 * proxy; the sandbox egress itself is stopped by the site's
 * DDoS-Guard page, so raw fetches from the build VM are impossible):
 *  - video page: /ja/videos/<slug>/
 *  - latest:     /ja/videos/ then /ja/videos/<n>/ (32 per page)
 *  - popular:    /ja/videos/?sort_by=video_viewed (all time; the
 *                site's period selector is disabled)
 *  - search:     /ja/search/<query>/ then /ja/search/<query>/<n>/
 *  - categories: /ja/categories/<slug>/ then .../<n>/, and
 *                ?sort_by= works on listings and categories
 *                (post_date / video_viewed / rating)
 * Cards are a single anchor wrapping the thumbnail img, whose alt
 * is the full title. Thumbnails are /contents/videos_screenshots/
 * ...jpg served with a ?format=avif query, stripped here so the
 * plain JPEG is loaded.
 *
 * Playback: the video page's player config carries signed KVS
 * get_file MP4 URLs (one per quality, <id>_pb_<q>p.mp4). As with
 * Xasiat, each file URL is resolved through OkHttp with redirects
 * disabled and the CDN Location is handed to the player, with the
 * session cookies + Referer as headers. 2160p is premium-gated on
 * the site; the free qualities are what the config offers guests.
 */
class Pimpbunny : AnimeHttpSource() {

    override val name = "Pimpbunny"

    override val baseUrl = "https://pimpbunny.com"

    override val lang = "all"

    override val supportsLatest = true

    private val noRedirectClient by lazy {
        client.newBuilder().followRedirects(false).build()
    }

    // On-device 2026-11-30: the site's DDoS-Guard serves the real
    // site to browsers (the app's WebView included) but answers the
    // source's requests with HTTP 403, and a WebView pass does not
    // rescue them. The app's default UA is an ancient Chrome, which
    // the check may be scoring down; present a current desktop
    // Chrome identity instead.
    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set(
            "User-Agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/131.0.0.0 Safari/537.36",
        )
        .set(
            "Accept",
            "text/html,application/xhtml+xml,application/xml;q=0.9," +
                "image/avif,image/webp,image/apng,*/*;q=0.8",
        )
        .set("Accept-Language", "ja,en-US;q=0.7,en;q=0.3")

    // ============================== Listing ==============================

    override fun popularAnimeRequest(page: Int): Request =
        GET(listingUrl("/ja/videos/", page, "video_viewed"), headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseListing(response)

    override fun latestUpdatesRequest(page: Int): Request =
        GET(listingUrl("/ja/videos/", page, ""), headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseListing(response)

    private fun listingUrl(path: String, page: Int, sortBy: String): String {
        val url = StringBuilder(baseUrl).append(path)
        if (page > 1) url.append("$page/")
        if (sortBy.isNotEmpty()) url.append("?sort_by=").append(sortBy)
        return url.toString()
    }

    private fun parseListing(response: Response): AnimesPage {
        val html = response.body.string()
        val document = org.jsoup.Jsoup.parse(html, response.request.url.toString())
        val seen = mutableSetOf<String>()
        val anime = mutableListOf<SAnime>()

        document.select("a[href*=/ja/videos/]").forEach { anchor ->
            val href = anchor.attr("abs:href")
            val slug = SLUG_REGEX.find(href)?.groupValues?.get(1)
                ?: return@forEach
            // Cards always wrap a thumbnail; bare text links (nav,
            // pagination numbers) do not.
            val img = anchor.selectFirst("img") ?: return@forEach
            if (!seen.add(slug)) return@forEach
            val title = img.attr("alt").trim()
                .ifBlank { anchor.attr("title").trim() }
                .ifBlank { anchor.text().trim() }
            if (title.isBlank()) return@forEach
            anime += SAnime.create().apply {
                setUrlWithoutDomain(href)
                this.title = title
                thumbnail_url = thumbFrom(anchor)
            }
        }

        // TEMP DIAGNOSTIC (v14.2, remove once resolved): v14.1 showed
        // "no results" on-device for every listing. When nothing was
        // parsed, surface what the app actually received as an error.
        if (anime.isEmpty()) {
            throw RuntimeException(diagnoseListing(response, html, document))
        }

        val currentPage = PAGE_NUM_REGEX.find(response.request.url.encodedPath)
            ?.groupValues?.get(1)?.toIntOrNull() ?: 1
        val hasNext = document.select("a[href]").any { anchor ->
            val href = anchor.attr("abs:href")
            val inSection = href.contains("/ja/videos/") ||
                href.contains("/ja/categories/") ||
                href.contains("/ja/search/") ||
                href.contains("/ja/tags/")
            if (!inSection) return@any false
            val text = anchor.text().trim()
            text == "次へ" || text.equals("next", ignoreCase = true) ||
                (text.toIntOrNull() ?: 0) > currentPage ||
                href.contains("/${currentPage + 1}/")
        }
        return AnimesPage(anime, hasNext)
    }

    /** TEMP DIAGNOSTIC (v14.2): see parseListing. Reports the HTTP
     *  status, page title, marker counts and the markup context of
     *  the first thumbnail URL, so a bot-check page, a markup change
     *  and a selector miss are distinguishable from one screenshot. */
    private fun diagnoseListing(
        response: Response,
        html: String,
        document: org.jsoup.nodes.Document,
    ): String {
        val shots = Regex("videos_screenshots").findAll(html).count()
        val vids = Regex("/ja/videos/").findAll(html).count()
        val idx = html.indexOf("videos_screenshots")
        val ctx = if (idx >= 0) {
            html.substring(maxOf(0, idx - 130), idx + 30)
                .replace(Regex("\\s+"), " ")
        } else {
            document.text().take(130)
        }
        return "PBDBG code=${response.code} len=${html.length} " +
            "title=${document.title().take(44)} | shots=$shots vids=$vids | $ctx"
    }

    /** KVS thumbnails are lazy-loaded: the real URL is in
     *  data-original / data-src / srcset, while `src` may hold a
     *  placeholder. The ?format=avif transform query is stripped so
     *  the plain JPEG is loaded. */
    private fun thumbFrom(container: Element): String? {
        val img = container.selectFirst("img") ?: return null
        val candidates = listOf(
            img.attr("abs:data-original"),
            img.attr("abs:data-src"),
            img.attr("abs:srcset").substringBefore(",").substringBefore(" ")
                .trim(),
            img.attr("abs:src"),
        )
        val url = candidates.firstOrNull { candidate ->
            candidate.startsWith("http") &&
                !candidate.contains("lazy") && !candidate.contains("placeholder") &&
                !candidate.contains("blank.") && !candidate.contains("no-image")
        } ?: return null
        return if (url.contains("videos_screenshots")) {
            url.substringBefore("?")
        } else {
            url
        }
    }

    // ============================== Search ==============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val q = query.trim()
        val sort = filters.filterIsInstance<SortFilter>().firstOrNull()
            ?.sortBy().orEmpty()
        if (q.isNotEmpty()) {
            // KVS search: /ja/search/<query>/ with spaces as "-",
            // paging is the /<page>/ path form (verified 2026-11-30:
            // page 2 returns a disjoint set of videos).
            val builder = baseUrl.toHttpUrl().newBuilder()
                .addPathSegment("ja")
                .addPathSegment("search")
                .addPathSegment(q.replace(Regex("\\s+"), "-"))
            if (page > 1) builder.addPathSegment(page.toString())
            builder.addPathSegment("")
            if (sort.isNotEmpty()) builder.addQueryParameter("sort_by", sort)
            return GET(builder.build().toString(), headers)
        }
        val slug = filters.filterIsInstance<CategoryFilter>().firstOrNull()
            ?.slug().orEmpty()
        return if (slug.isNotEmpty()) {
            GET(listingUrl("/ja/categories/$slug/", page, sort), headers)
        } else {
            GET(listingUrl("/ja/videos/", page, sort), headers)
        }
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseListing(response)

    override fun getFilterList(): AnimeFilterList =
        AnimeFilterList(CategoryFilter(), SortFilter())

    private class SortFilter : AnimeFilter.Select<String>(
        "並び替え（キーワード検索時は未確認）",
        arrayOf("最新", "人気・全期間", "高評価"),
    ) {
        fun sortBy(): String = arrayOf("", "video_viewed", "rating")[state]
    }

    private class CategoryFilter : AnimeFilter.Select<String>(
        "カテゴリ（キーワードなし時）",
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
            // NOTE: no thumbnail_url here on purpose: keep the
            // listing thumbnail (og:image is a different screenshot).
            author = document.select("a[href*=/onlyfans-creators/], a[href*=/ja/models/]")
                .firstOrNull { link ->
                    MODEL_REGEX.containsMatchIn(link.attr("abs:href")) &&
                        link.text().isNotBlank()
                }?.text()?.trim()?.takeIf { it.isNotBlank() }
            description = document.selectFirst("meta[name=description]")
                ?.attr("content")?.trim()?.takeIf { it.isNotBlank() }
                ?: document.selectFirst("meta[property=og:description]")
                    ?.attr("content")?.trim()?.takeIf { it.isNotBlank() }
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
        val candidates = collectCandidates(html)
        val videoHeaders = playbackHeaders(pageUrl)
        return candidates.mapNotNull { (fileUrl, label) ->
            val resolved = resolveFileUrl(fileUrl, videoHeaders)
                ?: return@mapNotNull null
            Video(resolved, label, resolved, videoHeaders)
        }
    }

    /** Candidate KVS file URLs with quality labels, best first. */
    private fun collectCandidates(html: String): List<Pair<String, String>> {
        if (html.isBlank()) return emptyList()
        val found = linkedMapOf<String, String>()
        fun add(rawUrl: String, label: String) {
            val url = rawUrl.replace("\\/", "/").replace("&amp;", "&")
                .trim().trim('"', '\'')
            if (!url.startsWith("http")) return
            if (!url.contains("/get_file/") && !url.contains(".mp4")) return
            if (url.contains("videos_screenshots")) return
            val height = HEIGHT_REGEX.find(url)?.groupValues?.get(1)?.toIntOrNull()
            val resolvedLabel = label.trim().ifBlank {
                if (height != null) "${height}p" else "Video"
            }
            if (!found.containsKey(url)) found[url] = resolvedLabel
        }
        // 1) flashvars: video_url / video_alt_url (+ their _text labels).
        VIDEO_URL_REGEX.find(html)?.let {
            add(it.groupValues[1], FLASHVAR_MAIN_TEXT_REGEX.find(html)?.groupValues?.get(1).orEmpty())
        }
        VIDEO_ALT_URL_REGEX.find(html)?.let {
            add(it.groupValues[1], FLASHVAR_ALT_TEXT_REGEX.find(html)?.groupValues?.get(1).orEmpty())
        }
        // 2) Any other get_file URL in the page (the player config
        //    lists one signed URL per quality).
        GET_FILE_REGEX.findAll(html).forEach { add(it.value, "") }
        return found.entries
            .sortedByDescending {
                HEIGHT_REGEX.find(it.key)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            }
            .map { it.key to it.value }
    }

    /** Headers for both the resolve request and the player: the
     *  session cookies matter to KVS, and the player cannot use the
     *  cookie jar. */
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

    /** KVS file URLs can 403 over HTTP/1.1; resolve the redirect
     *  target via OkHttp (HTTP/2) and hand the CDN URL to the
     *  player instead. Falls back to the file URL itself when the
     *  server answers it directly. */
    private fun resolveFileUrl(fileUrl: String, videoHeaders: Headers): String? {
        return runCatching {
            noRedirectClient.newCall(GET(fileUrl, videoHeaders)).execute().use { resp ->
                resp.header("Location") ?: fileUrl.takeIf { resp.isSuccessful }
            }
        }.getOrNull()
    }

    companion object {
        private val SLUG_REGEX = Regex("""/ja/videos/([^/?#]+)/?""")
        private val MODEL_REGEX = Regex("""/ja/(?:onlyfans-creators|models)/[^/?#]+/""")
        private val PAGE_NUM_REGEX = Regex("""/(\d+)/$""")
        private val HEIGHT_REGEX = Regex("""(\d{3,4})p""")
        private val GET_FILE_REGEX = Regex("""https?://[^"'\s<>]+/get_file/[^"'\s<>]+""")
        private val VIDEO_URL_REGEX = Regex("""video_url:\s*'([^']+)'""")
        private val VIDEO_ALT_URL_REGEX = Regex("""video_alt_url:\s*'([^']+)'""")
        private val FLASHVAR_MAIN_TEXT_REGEX = Regex("""video_url_text:\s*'([^']*)'""")
        private val FLASHVAR_ALT_TEXT_REGEX = Regex("""video_alt_url_text:\s*'([^']*)'""")
        private val FLASHVAR_TAGS_REGEX = Regex("""video_tags:\s*'([^']*)'""")
        private val FLASHVAR_CATEGORIES_REGEX = Regex("""video_categories:\s*'([^']*)'""")

        // From https://pimpbunny.com/ja/categories/ (verified 2026-11-30).
        private val CATEGORIES = listOf(
            "指定なし" to "",
            "4K" to "4k",
            "MILF" to "milf",
            "アジア" to "asian",
            "アナル" to "anal",
            "オナニー" to "masturbation",
            "コスプレ" to "cosplay",
            "ストリップ" to "striptease",
            "スリーサム" to "threesome",
            "セックス" to "sex",
            "ダブルペネトレーション" to "double-penetration",
            "ティーン" to "teen",
            "ディープスロート" to "deep-throat",
            "バニーガール" to "bunnies",
            "フェチ" to "fetish",
            "フェラ" to "blowjob",
            "ボンデージ" to "bdsm",
            "ラティーナ" to "latina",
            "レズビアン" to "lesbian",
            "大きい白いチンポ" to "bwc",
            "大きな黒いチンコ" to "bbc",
            "奇妙" to "bizarre-porn",
            "小柄" to "petite",
            "尻デカ白人" to "pawg",
            "巨乳" to "big-boobs",
            "独占" to "exclusive",
            "複数プレイ" to "gang-bang",
            "誘惑" to "seduction",
            "足" to "feet",
            "野外" to "outdoor",
        )
    }
}
