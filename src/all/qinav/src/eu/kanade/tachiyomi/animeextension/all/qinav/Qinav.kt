package eu.kanade.tachiyomi.animeextension.all.qinav

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.util.asJsoup
import okhttp3.FormBody
import okhttp3.Request
import okhttp3.Response

/**
 * Qinav (www.qinav.com) — Chinese aggregator, custom PHP.
 *
 * URL layout:
 *  - video page: /video/<id>.html
 *  - latest:     /new.html, paged /new-<page>.html
 *  - popular:    /hot.html, paged /hot-<page>.html
 *  - recommended: /like.html, paged /like-<page>.html (the site's
 *    推荐 listing; a distinct mix, verified 2026-11-30 — there are
 *    no today/week/month rankings anywhere on the site)
 *  - categories: /site/<group>/<cat>.html, paged ...-<page>.html
 *    (163 categories under 8 source groups; labels are prefixed with
 *    the group number because names repeat across groups)
 *    NOTE (2026-11-30): stations 2, 3, 4 and 5 serve empty category
 *    shells on the site itself (verified from the VM and from the
 *    user's own device browser — nav only, zero videos), so v14.2
 *    drops G2–G5 from the filter and keeps G1/G6/G7/G8 (96 entries).
 *    Station 7 serves 40 per page and does not paginate.
 *  - listing cards: div.list_box a[href^=/video/], title in li.title,
 *    thumbnail in img.lazy's `img` attribute (src is a placeholder),
 *    52 entries per page.
 *
 * Search is tag-keyword only: the site's form POSTs to
 * /?module=tags&action=keyword and 302-redirects to /tags/<id>.html
 * when the keyword matches a tag; otherwise there are no results
 * (no title search exists). The extension POSTs the same way and
 * parses the redirected tag listing; the resolved tag path is cached
 * so page 2+ can be requested as /tags/<id>-<page>.html.
 *
 * Playback: the video page iframes /embed/<id>.html, whose inline JS
 * holds the m3u8 in plain text (`const url = 'https://…/index.m3u8'`).
 * No encryption, no token, and streams answer without Referer
 * (master -> variant -> .ts segments all verified fetchable).
 */
class Qinav : AnimeHttpSource() {

    override val name = "Qinav"

    override val baseUrl = "https://www.qinav.com"

    override val lang = "all"

    override val supportsLatest = true

    // ============================== Listing ==============================

    override fun popularAnimeRequest(page: Int): Request =
        GET(pagedHtml("hot", page), headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseListing(response)

    override fun latestUpdatesRequest(page: Int): Request =
        GET(pagedHtml("new", page), headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseListing(response)

    private fun pagedHtml(base: String, page: Int): String =
        if (page <= 1) "$baseUrl/$base.html" else "$baseUrl/$base-$page.html"

    private fun parseListing(response: Response): AnimesPage {
        val document = response.asJsoup()
        val seen = mutableSetOf<String>()
        val anime = document.select("div.list_box a[href^=/video/]").mapNotNull { link ->
            val href = link.attr("abs:href")
            if (!VIDEO_PATH_REGEX.containsMatchIn(href)) return@mapNotNull null
            if (!seen.add(href)) return@mapNotNull null
            val title = link.selectFirst("li.title")?.text()?.trim()
                ?: link.attr("title")
            SAnime.create().apply {
                setUrlWithoutDomain(href)
                this.title = title.ifBlank { "Video" }
                thumbnail_url = link.selectFirst("img.lazy")?.attr("img")
                    ?.takeIf { it.startsWith("http") }
            }
        }
        // Next-page detection: the templates link to the next page as
        // "<base>-<page+1>.html" (verified on /new, /hot, /site/1/…,
        // /site/8/…). A bare count rule misfires: station 7 serves 40
        // per page and does not paginate at all (its -2 and /2 URLs
        // return page 1's exact video set), while full pages hold 52.
        val noExt = response.request.url.encodedPath.removeSuffix(".html")
        val curPage = PAGE_SUFFIX_REGEX.find(noExt)?.groupValues?.get(1)?.toInt() ?: 1
        val basePath = noExt.replace(PAGE_SUFFIX_REGEX, "")
        val hasNext = anime.isNotEmpty() &&
            document.selectFirst("a[href$=\"$basePath-${curPage + 1}.html\"]") != null
        return AnimesPage(anime, hasNext)
    }

    // ============================== Search ==============================

    // The tag path resolved by the last keyword search (for paging).
    @Volatile
    private var lastSearchTagPath: String? = null

    @Volatile
    private var lastSearchQuery: String? = null

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val category = filters.filterIsInstance<CategoryFilter>().firstOrNull()
        val path = category?.path().orEmpty()
        if (path.isNotEmpty()) {
            lastSearchTagPath = null
            lastSearchQuery = null
            val url = if (page <= 1) {
                "$baseUrl/site/$path.html"
            } else {
                "$baseUrl/site/$path-$page.html"
            }
            return GET(url, headers)
        }
        val sort = filters.filterIsInstance<SortFilter>().firstOrNull()?.value().orEmpty()
        if (sort.isNotEmpty() && query.isBlank()) {
            lastSearchTagPath = null
            lastSearchQuery = null
            return GET(pagedHtml(sort, page), headers)
        }
        if (page > 1 && query == lastSearchQuery && lastSearchTagPath != null) {
            return GET("$baseUrl$lastSearchTagPath-$page.html", headers)
        }
        lastSearchQuery = query
        lastSearchTagPath = null
        val body = FormBody.Builder().add("keyword", query.trim()).build()
        return POST("$baseUrl/?module=tags&action=keyword", headers, body)
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        // After the POST redirect, the final URL is /tags/<id>.html.
        val finalPath = response.request.url.encodedPath
        if (finalPath.startsWith("/tags/")) {
            lastSearchTagPath = finalPath.removeSuffix(".html")
        }
        return parseListing(response)
    }

    override fun getFilterList(): AnimeFilterList =
        AnimeFilterList(CategoryFilter(), SortFilter())

    private class SortFilter : AnimeFilter.Select<String>(
        "並び替え（キーワードなし時）",
        arrayOf("指定なし", "新着", "人気", "おすすめ"),
    ) {
        fun value(): String = arrayOf("", "new", "hot", "like")[state]
    }

    private class CategoryFilter : AnimeFilter.Select<String>(
        "カテゴリ",
        CATEGORIES.map { it.first }.toTypedArray(),
    ) {
        fun path(): String = CATEGORIES[state].second
    }

    // ============================== Details ==============================

    override fun animeDetailsParse(response: Response): SAnime {
        val document = response.asJsoup()
        return SAnime.create().apply {
            title = document.selectFirst("h1")?.text()?.trim()
                ?: document.title().substringBefore(" - ").trim()
            // NOTE: no thumbnail_url here on purpose: keep the listing
            // thumbnail (poster swaps have rendered blank in the app
            // for other sources).
            description = document.selectFirst("div.des")?.text()?.trim()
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
        val pageUrl = response.request.url.toString()
        val html = response.body.string()
        val embedUrl = EMBED_REGEX.find(html)?.groupValues?.get(1)?.let {
            if (it.startsWith("http")) it else baseUrl + it
        } ?: VIDEO_ID_REGEX.find(pageUrl)?.groupValues?.get(1)?.let { "$baseUrl/embed/$it.html" }
            ?: return emptyList()
        val embedHtml = runCatching {
            client.newCall(GET(embedUrl, headers)).execute().use { it.body.string() }
        }.getOrNull() ?: return emptyList()
        val stream = STREAM_REGEX.find(embedHtml)?.groupValues?.get(1)
            ?: return emptyList()
        val videoHeaders = headers.newBuilder()
            .set("Referer", embedUrl)
            .build()
        return listOf(Video(stream, "Video", stream, videoHeaders))
    }

    companion object {
        private val VIDEO_PATH_REGEX = Regex("""/video/\d+\.html""")
        private val PAGE_SUFFIX_REGEX = Regex("""-(\d+)$""")
        private val VIDEO_ID_REGEX = Regex("""/video/(\d+)\.html""")
        private val EMBED_REGEX = Regex("""<iframe[^>]+src="([^"]*/embed/[^"]+)"""")
        private val STREAM_REGEX = Regex("""const\s+url\s*=\s*'(https?://[^']+\.m3u8[^']*)'""")

        // All categories from https://www.qinav.com/site.html
        // (verified 2026-11-30). Label: "G<group> <name>", value: path.
        private val CATEGORIES = listOf(
            "指定なし" to "",
            "G1 大秀视频" to "1/42",
            "G1 国产精品" to "1/4",
            "G1 自拍偷拍" to "1/27",
            "G1 AV明星" to "1/28",
            "G1 动漫精品" to "1/20",
            "G1 日韩精品" to "1/23",
            "G1 欧美精品" to "1/3",
            "G1 教师学生" to "1/41",
            "G1 中文字幕" to "1/18",
            "G1 巨乳系列" to "1/36",
            "G1 3P合辑" to "1/32",
            "G1 人妻系列" to "1/16",
            "G1 制服诱惑" to "1/25",
            "G1 强奸乱伦" to "1/2",
            "G1 SM重味" to "1/40",
            "G1 日韩无码" to "1/1",
            "G1 伦理影片" to "1/22",
            "G6 国产情色" to "6/1",
            "G6 中文字幕" to "6/20",
            "G6 欧美情色" to "6/23",
            "G6 精品推荐" to "6/31",
            "G6 日本无码" to "6/2",
            "G6 成人动漫" to "6/22",
            "G6 长腿丝袜" to "6/25",
            "G6 网红主播" to "6/21",
            "G6 韩国伦理" to "6/27",
            "G6 香港伦理" to "6/28",
            "G6 邻家人妻" to "6/26",
            "G6 AV明星" to "6/3",
            "G6 国模私拍" to "6/24",
            "G6 AV明星1" to "6/35",
            "G7 亚洲有码" to "7/25",
            "G7 巨乳美乳" to "7/27",
            "G7 人妻熟女" to "7/28",
            "G7 女优系列" to "7/51",
            "G7 恋腿狂魔" to "7/63",
            "G7 萝莉少女" to "7/31",
            "G7 日本精品" to "7/37",
            "G7 口交颜射" to "7/36",
            "G7 制服丝袜" to "7/35",
            "G7 强奸乱伦" to "7/29",
            "G7 风情旗袍" to "7/53",
            "G7 欺辱凌辱" to "7/44",
            "G7 伦理三级" to "7/32",
            "G7 素人自拍" to "7/39",
            "G7 91探花" to "7/47",
            "G7 主播直播" to "7/23",
            "G7 网曝门" to "7/58",
            "G7 自拍偷拍" to "7/34",
            "G7 Cosplay" to "7/38",
            "G7 韩国御姐" to "7/41",
            "G7 古装扮演" to "7/50",
            "G7 网红流出" to "7/48",
            "G7 多人多P" to "7/46",
            "G7 中文字幕" to "7/26",
            "G7 瑜伽裤" to "7/55",
            "G7 野外露出" to "7/49",
            "G7 国产色情" to "7/22",
            "G7 精品推荐" to "7/20",
            "G7 成人动漫" to "7/33",
            "G7 欧美精品" to "7/30",
            "G7 可爱学生" to "7/52",
            "G7 兽耳系列" to "7/54",
            "G7 台湾辣妹" to "7/40",
            "G7 剧情介绍" to "7/45",
            "G7 亚洲无码" to "7/24",
            "G7 唯美港姐" to "7/42",
            "G7 闷骚护士" to "7/56",
            "G7 东南亚AV" to "7/43",
            "G7 女同性恋" to "7/60",
            "G7 男同性恋" to "7/61",
            "G7 传媒出品" to "7/59",
            "G8 强奸乱伦" to "8/16",
            "G8 中文字幕" to "8/6",
            "G8 女优明星" to "8/38",
            "G8 网爆黑料" to "8/36",
            "G8 制服诱惑" to "8/3",
            "G8 网红头条" to "8/35",
            "G8 AV解说" to "8/40",
            "G8 AI换脸" to "8/5",
            "G8 卡通动漫" to "8/7",
            "G8 美女主播" to "8/9",
            "G8 国产自拍" to "8/10",
            "G8 抖音视频" to "8/33",
            "G8 欧美无码" to "8/37",
            "G8 萝莉少女" to "8/12",
            "G8 无码专区" to "8/1",
            "G8 麻豆传媒" to "8/2",
            "G8 欧美系列" to "8/8",
            "G8 多人群交" to "8/14",
            "G8 熟女人妻" to "8/11",
            "G8 美乳巨乳" to "8/15",
            "G8 SM调教" to "8/39",
            "G8 三级伦理" to "8/4",
            "G8 韩国主播" to "8/34",
            "G8 女同性爱" to "8/13",
        )
    }
}
