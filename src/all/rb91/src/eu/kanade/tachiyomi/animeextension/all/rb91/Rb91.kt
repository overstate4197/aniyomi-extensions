package eu.kanade.tachiyomi.animeextension.all.rb91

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
import org.json.JSONObject
import java.net.URLEncoder

/**
 * 91RB (91rb.net, 91热爆） — custom PHP site with a public JSON API.
 *
 * API (no auth):
 *  - listing: GET /public/content?domain=91rb.net&zone=main
 *             &cat=<slug>&sort=<new|hot>&page=<n>&size=30
 *             -> {data:{total, list:[{url,title,cover,...}]}}
 *  - search:  GET /public/search?domain=91rb.net&zone=main
 *             &wd=<q>&page=<n>&size=30   (same list shape)
 *  - play:    the video page /videos/<id>/<slug>/ carries
 *             <figure class="qb-video" data-play="<ref>">; then
 *             GET /public/play-url?ref=<ref>&domain=91rb.net
 *             -> {data:{play_url, levels?, vip_locked, kind}}
 *             play_url is a signed m3u8 (own CDN, AES-128 HLS in
 *             standard form) or a direct MP4 (imported content).
 *             Signed URLs are short-lived by design, which is fine:
 *             the extension resolves them at playback time.
 *             In all sampled videos vip_locked was false and no
 *             guest quota was actually enforced.
 *
 * Latest = content sort=new, Popular = sort=hot. The API also
 * has two real rankings (the site's own sort buttons, verified
 * 2026-11-30 with disjoint, stably-paging result sets):
 * sort=like （好评） and sort=views （最多观看， all-time). They are
 * offered through the sort filter; a selected category filter
 * browses that category instead of searching.
 */
class Rb91 : AnimeHttpSource() {

    override val name = "91RB"

    override val baseUrl = "https://91rb.net"

    override val lang = "all"

    override val supportsLatest = true

    // ============================== Listing ==============================

    override fun popularAnimeRequest(page: Int): Request =
        GET(contentUrl(null, "hot", page), headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseApiListing(response)

    override fun latestUpdatesRequest(page: Int): Request =
        GET(contentUrl(null, "new", page), headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseApiListing(response)

    private fun contentUrl(cat: String?, sort: String, page: Int): String {
        val catPart = if (cat.isNullOrEmpty()) "" else "&cat=${URLEncoder.encode(cat, "UTF-8")}"
        return "$baseUrl/public/content?domain=91rb.net&zone=main$catPart&sort=$sort&page=$page&size=$PAGE_SIZE"
    }

    private fun parseApiListing(response: Response): AnimesPage {
        val root = JSONObject(response.body.string())
        val data = root.optJSONObject("data") ?: return AnimesPage(emptyList(), false)
        val total = data.optInt("total", 0)
        val list = data.optJSONArray("list") ?: return AnimesPage(emptyList(), false)
        val anime = (0 until list.length()).mapNotNull { i ->
            val item = list.optJSONObject(i) ?: return@mapNotNull null
            val url = item.optString("url")
            val title = item.optString("title")
            if (url.isBlank() || title.isBlank()) return@mapNotNull null
            SAnime.create().apply {
                this.url = url
                this.title = title
                thumbnail_url = item.optString("cover").takeIf { it.startsWith("http") }
            }
        }
        // The request URL carries page=<n>; derive hasNext from total.
        val page = PAGE_REGEX.find(response.request.url.toString())
            ?.groupValues?.get(1)?.toIntOrNull() ?: 1
        return AnimesPage(anime, page * PAGE_SIZE < total)
    }

    // ============================== Search ==============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val category = filters.filterIsInstance<CategoryFilter>().firstOrNull()
        val slug = category?.slug().orEmpty()
        val sort = filters.filterIsInstance<SortFilter>().firstOrNull()?.value() ?: "new"
        if (slug.isNotEmpty()) {
            return GET(contentUrl(slug, sort, page), headers)
        }
        if (query.isBlank()) {
            return GET(contentUrl(null, sort, page), headers)
        }
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        return GET(
            "$baseUrl/public/search?domain=91rb.net&zone=main&wd=$q&page=$page&size=$PAGE_SIZE",
            headers,
        )
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseApiListing(response)

    override fun getFilterList(): AnimeFilterList =
        AnimeFilterList(CategoryFilter(), SortFilter())

    private class SortFilter : AnimeFilter.Select<String>(
        "並び替え（検索時は無効）",
        arrayOf("新着", "人気", "高評価", "最多再生"),
    ) {
        fun value(): String = arrayOf("new", "hot", "like", "views")[state]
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
            title = document.selectFirst("h1.rb-play-title")?.text()?.trim()
                ?: document.title().substringBefore(" - ").trim()
            // NOTE: no thumbnail_url here on purpose: keep the listing
            // thumbnail (the page has no og:image anyway).
            val cats = document.select(".rb-info-row a[href*=/categories/]")
                .map { it.text().trim() }.filter { it.isNotBlank() }
            val tags = document.select(".rb-info-row a[href*=/tags/]")
                .map { it.text().trim() }.filter { it.isNotBlank() }
            genre = (cats + tags).distinct().joinToString(", ").takeIf { it.isNotBlank() }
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
        val ref = PLAY_REF_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()
        val apiUrl = "$baseUrl/public/play-url?ref=$ref&domain=91rb.net"
        val json = runCatching {
            client.newCall(GET(apiUrl, headers)).execute().use { it.body.string() }
        }.getOrNull() ?: return emptyList()
        val data = JSONObject(json).optJSONObject("data") ?: return emptyList()
        if (data.optBoolean("vip_locked", false) && !data.has("play_url")) {
            return emptyList()
        }
        val videos = mutableListOf<Video>()
        val levels = data.optJSONArray("levels")
        if (levels != null) {
            for (i in 0 until levels.length()) {
                val entry = levels.opt(i) ?: continue
                when (entry) {
                    is String -> if (entry.startsWith("http")) {
                        videos += Video(entry, labelFor(entry), entry)
                    }
                    is JSONObject -> {
                        val url = sequenceOf("url", "src", "file")
                            .map { entry.optString(it) }
                            .firstOrNull { it.startsWith("http") }
                        if (url != null) {
                            val label = sequenceOf("label", "quality", "name", "height")
                                .map { entry.optString(it) }
                                .firstOrNull { it.isNotBlank() } ?: labelFor(url)
                            videos += Video(url, label, url)
                        }
                    }
                }
            }
        }
        if (videos.isEmpty()) {
            val playUrl = data.optString("play_url")
            if (playUrl.startsWith("http")) {
                videos += Video(playUrl, labelFor(playUrl), playUrl)
            }
        }
        return videos
    }

    private fun labelFor(url: String): String = when {
        url.contains(".m3u8") -> "HLS"
        url.contains("720") -> "720p"
        url.contains("480") -> "480p"
        url.contains(".mp4") -> "MP4"
        else -> "Video"
    }

    companion object {
        private const val PAGE_SIZE = 30
        private val PAGE_REGEX = Regex("""[?&]page=(\d+)""")
        private val PLAY_REF_REGEX = Regex("""data-play="(\d+)"""")

        // All categories from the site navigation (verified 2026-11-30).
        private val CATEGORIES = listOf(
            "指定なし" to "",
            "国产自拍" to "gouchang",
            "中文字幕" to "zm",
            "偷拍视频" to "tp",
            "动漫视频" to "dm",
            "欧美自拍" to "om",
            "港台三级" to "3j",
            "日本无码" to "wm",
            "日本有码" to "ym",
            "日韩三级" to "rh",
            "网红主播" to "zb",
            "厕所偷拍" to "cd",
            "韩国BJ" to "bj",
            "国模私拍" to "gm",
            "日本高清" to "hd",
            "JVID视频" to "jvid",
            "短视频" to "d88b0eb7fb6695a733eaa9bf8beda343",
            "欧美小视频" to "58ad36b63f0a78230c2aba5ef5aa3c47",
            "无码短片" to "d8e40c9fe93f1ea8eabf80be50d21f0b",
            "91视频" to "91porn",
            "日韩自拍" to "b9e3c2a70ea261eb3a1265e43fa62127",
            "SM重口味" to "sm",
            "华语AV" to "cnav",
            "印度视频" to "cad060f30a4951e086366444cd2d86c6",
            "街头扒衣" to "11b28fb76023824662845bcd5d5e0aba",
            "街拍抄底" to "4ce72308c41d9b86bd853afea6f48112",
            "OnlyFans" to "onlyfan",
            "FC2視頻" to "fc2-porn",
            "亞洲SM" to "sm2",
            "SWAG" to "swag",
            "韩国主播" to "korea-live",
        )
    }
}
