package eu.kanade.tachiyomi.animeextension.all.kissjav

import android.util.Base64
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
 * KissJAV — kissjav.li (kissjav.com redirects there). A KVS tube:
 * listings live under /latest-updates/, /most-popular/,
 * /categories/<slug>/ and /search/<query>/, all with path paging,
 * and sorts ride along as ?sort_by=. Cards are the generic KVS
 * anchor + lazy img form. A video page's kt_player flashvars hold
 * a single stream: video_url is the base64 of a signed get_file
 * URL that 302-redirects to the CDN MP4, resolved the same way
 * as the Xasiat source.
 */
class Kissjav : AnimeHttpSource() {

    override val name = "Kissjav"

    override val baseUrl = "https://kissjav.li"

    override val lang = "all"

    override val supportsLatest = true

    private val noRedirectClient by lazy {
        client.newBuilder().followRedirects(false).build()
    }

    // ============================== Popular / Latest ==============================

    override fun popularAnimeRequest(page: Int): Request =
        GET(sortUrl("/most-popular/", page, "video_viewed"), headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseListing(response)

    override fun latestUpdatesRequest(page: Int): Request =
        GET(pageUrl("/latest-updates/", page), headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseListing(response)

    // ============================== Search ==============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        if (query.isNotBlank()) {
            return GET(pageUrl("/search/${query.trim()}/", page), headers)
        }
        val category = filters.filterIsInstance<CategoryFilter>().firstOrNull()
            ?.slug()?.takeIf { it.isNotBlank() }
        val sort = filters.filterIsInstance<SortFilter>().firstOrNull()
            ?.sortBy()?.takeIf { it.isNotBlank() }
        val path = if (category != null) "/categories/$category/" else "/latest-updates/"
        return GET(sortUrl(path, page, sort), headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseListing(response)

    /** Page 1 keeps the bare path; later pages append /<n>/. */
    private fun pageUrl(path: String, page: Int): String =
        if (page <= 1) baseUrl + path else "$baseUrl$path$page/"

    private fun sortUrl(path: String, page: Int, sort: String?): String {
        val url = pageUrl(path, page)
        return if (sort.isNullOrBlank()) url else "$url?sort_by=$sort"
    }

    // ============================== Listing parsing ==============================

    private fun parseListing(response: Response): AnimesPage {
        val document = response.asJsoup()
        val seen = mutableSetOf<String>()
        val anime = mutableListOf<SAnime>()
        document.select("a[href*=/video/]").forEach { anchor ->
            val href = anchor.attr("abs:href")
            val id = ID_REGEX.find(href)?.groupValues?.get(1) ?: return@forEach
            val img = anchor.selectFirst("img") ?: return@forEach
            if (!seen.add(id)) return@forEach
            val title = anchor.attr("title").ifBlank { img.attr("alt") }
                .ifBlank { anchor.text() }
            if (title.isBlank()) return@forEach
            anime += SAnime.create().apply {
                this.title = title
                setUrlWithoutDomain(href)
                thumbnail_url = thumbFrom(img)
            }
        }
        val currentPage = PAGE_NUM_REGEX.find(response.request.url.encodedPath)
            ?.groupValues?.get(1)?.toIntOrNull() ?: 1
        val hasNext = document.select("a[href]").any { a ->
            val p = PAGE_NUM_REGEX.find(a.attr("abs:href").substringBefore('?'))
                ?.groupValues?.get(1)?.toIntOrNull()
            p != null && p > currentPage
        }
        return AnimesPage(anime, hasNext)
    }

    private fun thumbFrom(img: Element): String? {
        val raw = sequenceOf("data-original", "data-src", "srcset", "src")
            .map { img.attr(it).substringBefore(',').substringBefore(' ').trim() }
            .firstOrNull {
                it.isNotBlank() && !it.startsWith("data:") &&
                    !it.contains("lazy") && !it.contains("placeholder") &&
                    !it.contains("blank") && !it.contains("no-image")
            } ?: return null
        return if (raw.startsWith("//")) "https:$raw" else raw
    }

    // ============================== Details ==============================

    override fun animeDetailsParse(response: Response): SAnime {
        val document = response.asJsoup()
        val html = document.html()
        return SAnime.create().apply {
            title = document.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
                ?: document.selectFirst("meta[property=og:title]")?.attr("content")
                    ?.substringBefore(" | ")?.trim().orEmpty()
            thumbnail_url = document.selectFirst("meta[property=og:image]")
                ?.attr("content")?.takeIf { it.isNotBlank() }
                ?.let { if (it.startsWith("//")) "https:$it" else it }
            val models = flashvarList(html, "video_models")
            if (models.isNotEmpty()) author = models.joinToString(", ")
            val genres = (flashvarList(html, "video_categories") + flashvarList(html, "video_tags"))
                .distinct()
            genre = if (genres.isNotEmpty()) {
                genres.joinToString(", ")
            } else {
                document.select("a[href*=/categories/]").eachText()
                    .map { it.trim() }.filter { it.isNotBlank() }
                    .distinct().joinToString(", ")
            }
        }
    }

    private fun flashvarList(html: String, key: String): List<String> {
        val raw = Regex("""$key:\s*'([^']*)'""").find(html)?.groupValues?.get(1)
            ?: return emptyList()
        return raw.split(',').map { it.trim() }.filter { it.isNotBlank() }
    }

    // ============================== Episodes ==============================

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val title = document.selectFirst("h1")?.text()
            ?.ifBlank { null } ?: "Video"
        return listOf(
            SEpisode.create().apply {
                name = "Video"
                episode_number = 1f
                setUrlWithoutDomain(response.request.url.toString())
                scanlator = title
            },
        )
    }

    // ============================== Videos ==============================

    override fun videoListParse(response: Response): List<Video> {
        val html = response.body.string()
        val encoded = VIDEO_URL_REGEX.find(html)?.groupValues?.get(1)
            ?: return emptyList()
        val fileUrl = runCatching {
            String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
        }.getOrNull()?.takeIf { it.startsWith("http") } ?: return emptyList()
        val pageUrl = response.request.url.toString()
        val resolved = resolveFileUrl(fileUrl, pageUrl)
        return listOf(Video(resolved, "Video", resolved, playbackHeaders(pageUrl)))
    }

    private fun playbackHeaders(referer: String): Headers {
        val builder = Headers.Builder()
            .add("Referer", referer)
            .add("User-Agent", headers["User-Agent"] ?: DEFAULT_UA)
        client.cookieJar.loadForRequest(referer.toHttpUrl())
            .takeIf { it.isNotEmpty() }
            ?.let { cookies ->
                builder.add(
                    "Cookie",
                    cookies.joinToString("; ") { "${it.name}=${it.value}" },
                )
            }
        return builder.build()
    }

    /** The signed get_file URLs answer with a redirect to the CDN;
     *  the player gets the final URL directly. */
    private fun resolveFileUrl(fileUrl: String, referer: String): String {
        val request = Request.Builder()
            .url(fileUrl)
            .headers(playbackHeaders(referer))
            .get()
            .build()
        return runCatching {
            noRedirectClient.newCall(request).execute().use { resp ->
                resp.header("Location")?.takeIf { it.isNotBlank() } ?: fileUrl
            }
        }.getOrDefault(fileUrl)
    }

    // ============================== Filters ==============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        CategoryFilter(),
        SortFilter(),
    )

    private class CategoryFilter : AnimeFilter.Select<String>(
        "カテゴリ",
        CATEGORIES.map { it.first }.toTypedArray(),
    ) {
        fun slug(): String = CATEGORIES[state].second
    }

    private class SortFilter : AnimeFilter.Select<String>(
        "並び替え",
        SORTS.map { it.first }.toTypedArray(),
    ) {
        fun sortBy(): String = SORTS[state].second
    }

    companion object {
        private val CATEGORIES = listOf(
            "なし" to "",
            "KVIP" to "vip",
            "JVIP" to "jvip",
            "Korean Porn" to "korean-porn",
            "Korean BJ" to "korean-bj",
            "FC2PPV" to "fc2ppv",
            "JAV" to "jav",
            "MyFans" to "myfans",
            "Voyeur JP" to "voyeur-jp",
            "CHINA" to "china",
            "Asian Leak" to "asian-leak",
            "MIB" to "mib",
        )
        private val SORTS = listOf(
            "最新" to "",
            "人気・今日" to "video_viewed_today",
            "人気・今週" to "video_viewed_week",
            "人気・今月" to "video_viewed_month",
            "人気・全期間" to "video_viewed",
            "高評価" to "rating",
            "コメント数" to "most_commented",
            "お気に入り数" to "most_favourited",
            "長い順" to "duration",
        )
        private val ID_REGEX = Regex("""/video/(\d+)""")
        private val PAGE_NUM_REGEX = Regex("""/(\d+)/?$""")
        private val VIDEO_URL_REGEX = Regex("""video_url:\s*'([A-Za-z0-9+/=]+)'""")
        private const val DEFAULT_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    }
}
