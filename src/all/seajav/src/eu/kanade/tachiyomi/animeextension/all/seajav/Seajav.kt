package eu.kanade.tachiyomi.animeextension.all.seajav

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
import okhttp3.Request
import okhttp3.Response
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Seajav (seajav.com) — Maccms v10 with a custom template.
 *
 * URL layout:
 *  - video page: /video/<id>-<sid>-<nid>.html (always -1-1 in practice)
 *  - latest:     /categories/99.html （最新影片）, paged ...-<page>.html
 *  - categories: /categories/<id>.html, paged ...-<page>.html
 *  - search:     /search.html?wd=<q> (page 1),
 *                /search/page/<n>/wd/<q>.html (page 2+)
 *  - listing cards: div.thumbnail, 16 per page; the cover is
 *    img.lozad's `src` (data-src can be a placeholder on the homepage).
 *
 * Rankings exist via the site's own rewrite (verified
 * 2026-11-30): /show/<cat>/by/<time|hits|score>.html, paged
 * /show/<cat>/by/<x>/page/<n>.html. The Popular tab is category
 * 99 by hits; the same sorts apply to category browsing through
 * the sort filter.
 *
 * Playback (Maccms standard): the video page carries an inline
 * `var player_aaaa={...}` JSON whose `url` field is the stream.
 * encrypt 0 = plain m3u8 (all samples), 1 = percent-escaped,
 * 2 = base64 — the latter two are handled defensively. Streams on
 * the main CDN answer with no Referer at all.
 */
class Seajav : AnimeHttpSource() {

    override val name = "Seajav"

    override val baseUrl = "https://seajav.com"

    override val lang = "all"

    override val supportsLatest = true

    // ============================== Listing ==============================

    override fun popularAnimeRequest(page: Int): Request =
        GET(sortedUrl(99, "hits", page), headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseListing(response)

    override fun latestUpdatesRequest(page: Int): Request =
        GET(categoryUrl(99, page), headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseListing(response)

    private fun categoryUrl(id: Int, page: Int): String =
        if (page <= 1) "$baseUrl/categories/$id.html" else "$baseUrl/categories/$id-$page.html"

    private fun sortedUrl(id: Int, by: String, page: Int): String =
        if (page <= 1) {
            "$baseUrl/show/$id/by/$by.html"
        } else {
            "$baseUrl/show/$id/by/$by/page/$page.html"
        }

    private fun parseListing(response: Response): AnimesPage {
        val document = response.asJsoup()
        val seen = mutableSetOf<String>()
        val anime = document.select("div.thumbnail").mapNotNull { card ->
            val link = card.selectFirst("a[href^=/video/]") ?: return@mapNotNull null
            val href = link.attr("abs:href")
            if (!VIDEO_PATH_REGEX.containsMatchIn(href)) return@mapNotNull null
            if (!seen.add(href)) return@mapNotNull null
            val img = card.selectFirst("img.lozad") ?: card.selectFirst("img")
            val title = img?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
                ?: card.select("a[href^=/video/]").lastOrNull()?.text()?.trim()
                ?: return@mapNotNull null
            val src = img?.attr("abs:src").orEmpty()
            val dataSrc = img?.attr("abs:data-src").orEmpty()
            val thumb = when {
                src.startsWith("http") && !src.contains("cover.jpg") -> src
                dataSrc.startsWith("http") && !dataSrc.contains("cover.jpg") -> dataSrc
                src.startsWith("http") -> src
                else -> null
            }
            SAnime.create().apply {
                setUrlWithoutDomain(href)
                this.title = title
                thumbnail_url = thumb
            }
        }
        return AnimesPage(anime, anime.size >= 16)
    }

    // ============================== Search ==============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val category = filters.filterIsInstance<CategoryFilter>().firstOrNull()
        val catId = category?.id() ?: 0
        if (catId != 0) {
            val by = filters.filterIsInstance<SortFilter>().firstOrNull()?.by().orEmpty()
            return if (by.isEmpty()) {
                GET(categoryUrl(catId, page), headers)
            } else {
                GET(sortedUrl(catId, by, page), headers)
            }
        }
        val q = query.trim()
        val url = if (page <= 1) {
            "$baseUrl/search.html?wd=${URLEncoder.encode(q, "UTF-8")}"
        } else {
            "$baseUrl/search/page/$page/wd/${URLEncoder.encode(q, "UTF-8")}.html"
        }
        return GET(url, headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseListing(response)

    override fun getFilterList(): AnimeFilterList =
        AnimeFilterList(CategoryFilter(), SortFilter())

    private class SortFilter : AnimeFilter.Select<String>(
        "並び替え（カテゴリ選択時）",
        arrayOf("新着順", "人気順", "高評価順"),
    ) {
        // "" keeps the plain category URL; hits/score use the
        // /show/<cat>/by/<x>.html rewrite (verified 2026-11-30).
        fun by(): String = arrayOf("", "hits", "score")[state]
    }

    private class CategoryFilter : AnimeFilter.Select<String>(
        "カテゴリ",
        CATEGORIES.map { it.first }.toTypedArray(),
    ) {
        fun id(): Int = CATEGORIES[state].second
    }

    // ============================== Details ==============================

    override fun animeDetailsParse(response: Response): SAnime {
        val document = response.asJsoup()
        val html = document.html()
        return SAnime.create().apply {
            title = document.selectFirst("h1")?.text()?.trim()
                ?: document.title().substringBefore(" 第").trim()
            // NOTE: no thumbnail_url here on purpose: keep the listing
            // thumbnail (the site has no og:image anyway).
            genre = VOD_CLASS_REGEX.find(html)?.groupValues?.get(1)
                ?.takeIf { it.isNotBlank() }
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
        val config = PLAYER_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()
        val rawUrl = JSON_URL_REGEX.find(config)?.groupValues?.get(1) ?: return emptyList()
        val encrypt = JSON_ENCRYPT_REGEX.find(config)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        var stream = rawUrl.replace("\\/", "/")
        stream = when (encrypt) {
            1 -> runCatching { URLDecoder.decode(stream, "UTF-8") }.getOrDefault(stream)
            2 -> runCatching {
                String(Base64.decode(stream, Base64.DEFAULT), Charsets.UTF_8)
            }.getOrDefault(stream)
            else -> stream
        }
        if (!stream.startsWith("http")) return emptyList()
        return listOf(Video(stream, "Video", stream))
    }

    companion object {
        private val VIDEO_PATH_REGEX = Regex("""/video/\d+-\d+-\d+\.html""")
        private val PLAYER_REGEX = Regex("""var\s+player_aaaa\s*=\s*(\{.*?\})\s*</script>""", RegexOption.DOT_MATCHES_ALL)
        private val JSON_URL_REGEX = Regex(""""url"\s*:\s*"([^"]+)"""")
        private val JSON_ENCRYPT_REGEX = Regex(""""encrypt"\s*:\s*(\d+)""")
        private val VOD_CLASS_REGEX = Regex(""""vod_class"\s*:\s*"([^"]*)"""")

        // All categories from the site navigation (verified 2026-11-30).
        // 99 最新影片 is the Latest listing itself, so it is not repeated.
        private val CATEGORIES = listOf(
            "指定なし" to 0,
            "国产自拍" to 1,
            "日本AV" to 2,
            "91porn" to 3,
            "国产AV" to 4,
            "高清AV" to 6,
            "无码AV" to 7,
            "中文字幕AV" to 8,
            "无码流出" to 9,
            "三上悠亚AV" to 10,
            "FC2PPV" to 11,
            "自拍流出" to 13,
            "福利姬" to 14,
            "91视频" to 20,
            "麻豆视频" to 21,
            "91制片厂" to 22,
            "天美传媒" to 23,
            "蜜桃传媒" to 24,
            "星空传媒" to 26,
            "精东影业" to 27,
            "糖心Vlog" to 37,
            "91探花" to 38,
            "杏吧视频" to 39,
            "素人AV" to 40,
            "AI明星" to 41,
        )
    }
}
