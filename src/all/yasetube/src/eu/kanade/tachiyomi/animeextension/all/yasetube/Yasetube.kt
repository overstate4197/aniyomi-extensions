package eu.kanade.tachiyomi.animeextension.all.yasetube

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response

/**
 * Yasetube (www.yasetube.com, 亚色影库) — WordPress tube (WP-Script theme)
 * importing KVS-hosted Chinese content.
 *
 * URL layout:
 *  - video page: /video/<slug> (slug is the title, percent-encoded)
 *  - latest:     /?filter=latest, paged as /page/<n>?filter=latest
 *  - popular:    /?filter=popular (same paging)
 *  - search:     /?s=<query>, paged as /page/<n>?s=<query>
 *  - categories: /video/category/<slug>, paged as .../page/<n>
 *  - listing cards are article.loop-video (20 per listing page)
 *
 * Playback is trivial: the video page carries schema.org VideoObject
 * meta tags, and itemprop="contentUrl" is a direct MP4 on the CDN
 * (e.g. https://<cdn>/mp4/media/videos/mp4/<id>_480p.mp4). Only one
 * quality exists per video (sibling heights 404 — verified).
 * The MP4 answers plain requests (range 206) with no Referer needed.
 *
 * Tags exist (~1000) but are too many and too noisy for a filter, so
 * only the 6 categories are offered.
 */
class Yasetube : AnimeHttpSource() {

    override val name = "Yasetube"

    override val baseUrl = "https://www.yasetube.com"

    override val lang = "all"

    override val supportsLatest = true

    // ============================== Listing ==============================

    override fun popularAnimeRequest(page: Int): Request =
        GET(filterUrl("popular", page), headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseListing(response)

    override fun latestUpdatesRequest(page: Int): Request =
        GET(filterUrl("latest", page), headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseListing(response)

    private fun filterUrl(filter: String, page: Int): String {
        val builder = baseUrl.toHttpUrl().newBuilder()
        if (page > 1) {
            builder.addPathSegment("page")
            builder.addPathSegment(page.toString())
        }
        builder.addQueryParameter("filter", filter)
        return builder.build().toString()
    }

    private fun parseListing(response: Response): AnimesPage {
        val document = response.asJsoup()
        val seen = mutableSetOf<String>()
        val anime = document.select("article.loop-video").mapNotNull { item ->
            val link = item.selectFirst("a[href*=/video/]") ?: return@mapNotNull null
            val href = link.attr("abs:href")
            if (href.contains("/video/category/") || href.contains("/video/tag/")) {
                return@mapNotNull null
            }
            if (!seen.add(href)) return@mapNotNull null
            val title = link.attr("title").ifBlank {
                item.selectFirst("img")?.attr("alt").orEmpty()
            }
            SAnime.create().apply {
                setUrlWithoutDomain(href)
                this.title = title.ifBlank { "Video" }
                thumbnail_url = item.attr("data-main-thumb").takeIf { it.startsWith("http") }
                    ?: item.selectFirst("img")?.attr("abs:src")?.takeIf { it.startsWith("http") }
            }
        }
        val currentPage = PAGE_NUM_REGEX.find(response.request.url.encodedPath)
            ?.groupValues?.get(1)?.toIntOrNull() ?: 1
        val hasNext = document.select("a[href]").any {
            it.attr("abs:href").contains("/page/${currentPage + 1}")
        }
        return AnimesPage(anime, hasNext)
    }

    // ============================== Search ==============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val category = filters.filterIsInstance<CategoryFilter>().firstOrNull()
        val slug = category?.slug().orEmpty()
        if (slug.isNotEmpty()) {
            val builder = baseUrl.toHttpUrl().newBuilder()
                .addPathSegment("video")
                .addPathSegment("category")
                .addPathSegment(slug)
            if (page > 1) {
                builder.addPathSegment("page")
                builder.addPathSegment(page.toString())
            }
            return GET(builder.build().toString(), headers)
        }
        val sort = filters.filterIsInstance<SortFilter>().firstOrNull()?.value().orEmpty()
        if (query.isBlank() && sort.isNotEmpty()) {
            return GET(filterUrl(sort, page), headers)
        }
        val builder = baseUrl.toHttpUrl().newBuilder()
        if (page > 1) {
            builder.addPathSegment("page")
            builder.addPathSegment(page.toString())
        }
        builder.addQueryParameter("s", query.trim())
        return GET(builder.build().toString(), headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseListing(response)

    override fun getFilterList(): AnimeFilterList =
        AnimeFilterList(CategoryFilter(), SortFilter())

    private class SortFilter : AnimeFilter.Select<String>(
        "並び替え（キーワードなし時）",
        arrayOf("指定なし", "最新", "人気", "最多再生"),
    ) {
        // The site's own sort UI offers exactly latest / popular /
        // most-viewed / longest / random; most-viewed is a real,
        // distinct ranking (verified 2026-11-30). Longest is a
        // duration sort and random is non-deterministic, so only
        // most-viewed is added here.
        fun value(): String = arrayOf("", "latest", "popular", "most-viewed")[state]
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
        return SAnime.create().apply {
            title = document.selectFirst("meta[itemprop=name]")?.attr("content")?.trim()
                ?: document.selectFirst("h1")?.text()?.trim()
                ?: document.title().substringBefore(" – ").trim()
            // NOTE: no thumbnail_url here on purpose: keep the listing
            // thumbnail (poster swaps have rendered blank in the app
            // for other sources).
            description = document.selectFirst("meta[itemprop=description]")?.attr("content")
                ?.trim()?.takeIf { it.isNotBlank() && it != title }
            genre = document.select("a[href*=/video/category/]")
                .map { it.text().trim() }
                .filter { it.isNotBlank() && !it.contains("related", ignoreCase = true) }
                .distinct()
                .joinToString(", ")
                .takeIf { it.isNotBlank() }
            status = SAnime.COMPLETED
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListParse(response: Response): List<SEpisode> {
        return listOf(
            SEpisode.create().apply {
                name = "Video"
                episode_number = 1f
                url = response.request.url.encodedPath
            },
        )
    }

    // ============================== Videos ==============================

    override fun videoListRequest(episode: SEpisode): Request =
        GET(baseUrl + episode.url, headers)

    override fun videoListParse(response: Response): List<Video> {
        val html = response.body.string()
        val videoUrl = CONTENT_URL_REGEX.find(html)?.groupValues?.get(1)
            ?: MP4_REGEX.find(html)?.groupValues?.get(1)
            ?: return emptyList()
        val quality = HEIGHT_REGEX.find(videoUrl)?.groupValues?.get(1)?.let { "${it}p" }
            ?: "Video"
        val videoHeaders = headers.newBuilder()
            .set("Referer", response.request.url.toString())
            .build()
        return listOf(Video(videoUrl, quality, videoUrl, videoHeaders))
    }

    companion object {
        private val PAGE_NUM_REGEX = Regex("""/page/(\d+)""")
        private val CONTENT_URL_REGEX = Regex("""itemprop="contentUrl"\s+content="([^"]+)"""")
        private val MP4_REGEX = Regex("""(https?://[^"'\s]+/mp4/media/videos/mp4/[^"'\s]+\.mp4)""")
        private val HEIGHT_REGEX = Regex("""_(\d{3,4})p\.mp4""")

        // From https://www.yasetube.com/categories (verified 2026-11-30).
        private val CATEGORIES = listOf(
            "指定なし" to "",
            "女厕偷拍" to "nvce",
            "偷拍自拍" to "dalu",
            "品牌传媒" to "madou",
            "FC2 PPV" to "fc2-ppv",
            "Mesubuta系列" to "me",
            "MILF人妻无码" to "milf",
        )
    }
}
