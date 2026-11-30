package eu.kanade.tachiyomi.animeextension.all.porny91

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
import java.net.URLEncoder

/**
 * 91Porny (91porny.com) — custom Chinese tube with three sections:
 *  - 91视频 (main): detail /video/view/<hex> (or /video/viewhd/<hex>),
 *    listing /video/category/hd/<page>
 *  - 蝌蚪 (kedou):  detail /videos/view/<id>/<slug>/,
 *    listing /videos?page=<n> (top-rated), categories
 *    /videos/categories/<slug>?page=<n>
 *  - 精品 (vod):    detail /vod/view/<code>, listing /vod?page=<n>
 *
 * All sections share div.video-elem cards with a.display for the
 * link and a.title for the title; 24 real cards per page (ad cards
 * link off-site and are filtered out by the href patterns). The
 * cover markup differs: main-section cards carry an
 * <img class="img"> inside a.display, kedou/vod cards a div.img
 * background-image (both handled in parseListing).
 *
 * Latest = main section's true chronological listing (category
 * slug "latest"; the "hd" listing used through v14.2 is an HD-only
 * subset). Popular = kedou top-rated listing. The main section
 * has a full ranking menu at /video/category/<slug>/<page>
 * (hot-list 当前最热， top-list 本月最热， top-last 上月最热，
 * recent-rating 最近得分， month-discuss 本月讨论， top-favorite
 * 本月收藏， most-favorite 收藏最多， recent-favorite 最近加精 —
 * all verified distinct 2026-11-30), and kedou has KVS sorts at
 * /videos/<sort>/<page> (most-popular and latest-updates are real;
 * the plain /videos listing equals top-rated). Both are offered
 * as browse filters. Search uses the site's
 * /search?keywords=<q>&page=<n> with an optional &category= facet;
 * with an empty query the section filter browses that section.
 *
 * Playback: every detail page carries the stream in the static HTML
 * as <video data-src="..."> (main/vod: signed m3u8; kedou: a KVS
 * get_file MP4 link that redirects to the file). No extra requests.
 *
 * KNOWN LIMITATION: on the main section roughly half of the sampled
 * videos are guest-restricted — the playlist then contains only a
 * 6-second notice clip (__vnotice). There is no marker in the static
 * HTML and no extension-side workaround; full playback of those
 * videos appears to require a site account/VIP. Kedou and vod
 * samples were full-length.
 */
class Porny91 : AnimeHttpSource() {

    override val name = "91Porny"

    override val baseUrl = "https://91porny.com"

    override val lang = "all"

    override val supportsLatest = true

    // ============================== Listing ==============================

    override fun popularAnimeRequest(page: Int): Request =
        GET("$baseUrl/videos?page=$page", headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseListing(response)

    override fun latestUpdatesRequest(page: Int): Request =
        GET("$baseUrl/video/category/latest/$page", headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseListing(response)

    private fun parseListing(response: Response): AnimesPage {
        val document = response.asJsoup()
        val seen = mutableSetOf<String>()
        val anime = document.select("div.video-elem").mapNotNull { card ->
            val link = card.selectFirst("a.display") ?: return@mapNotNull null
            val href = link.attr("abs:href")
            if (!DETAIL_REGEX.containsMatchIn(href)) return@mapNotNull null
            if (!seen.add(href)) return@mapNotNull null
            val title = card.selectFirst("a.title")?.text()?.trim()
                ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            // Covers differ per section: the main section puts an
            // <img class="img"> inside a.display, while kedou/vod use
            // a div.img background-image. Prefer the img; the v14.1
            // parser only read div.img, so main-section cards (the
            // Latest tab) all ended up with no cover of their own.
            val thumb = card.selectFirst("a.display img")?.attr("abs:src")
                ?.takeIf { it.isNotBlank() }
                ?: card.selectFirst("div.img")?.attr("style")
                    ?.let { BG_URL_REGEX.find(it)?.groupValues?.get(1) }
                    ?.let { if (it.startsWith("//")) "https:$it" else it }
            SAnime.create().apply {
                setUrlWithoutDomain(href)
                this.title = title
                thumbnail_url = thumb
            }
        }
        return AnimesPage(anime, anime.size >= 24)
    }

    // ============================== Search ==============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val section = filters.filterIsInstance<SectionFilter>().firstOrNull()?.section() ?: "all"
        val kedouCat = filters.filterIsInstance<KedouCategoryFilter>().firstOrNull()?.slug().orEmpty()
        val q = query.trim()
        if (q.isEmpty()) {
            // Browse mode: no keyword, just open the chosen section.
            val mainSort = filters.filterIsInstance<MainSortFilter>().firstOrNull()
                ?.slug().orEmpty()
            val kedouSort = filters.filterIsInstance<KedouSortFilter>().firstOrNull()
                ?.path().orEmpty()
            val url = when (section) {
                "kedou" -> when {
                    kedouCat.isNotEmpty() ->
                        "$baseUrl/videos/categories/$kedouCat?page=$page"
                    kedouSort.isNotEmpty() -> "$baseUrl/videos/$kedouSort/$page"
                    else -> "$baseUrl/videos?page=$page"
                }
                "vod" -> "$baseUrl/vod?page=$page"
                else -> "$baseUrl/video/category/${mainSort.ifEmpty { "hd" }}/$page"
            }
            return GET(url, headers)
        }
        val facet = when (section) {
            "main" -> "&category=91"
            "kedou" -> "&category=kedou"
            "vod" -> "&category=vod"
            else -> ""
        }
        val url = "$baseUrl/search?keywords=${URLEncoder.encode(q, "UTF-8")}&page=$page$facet"
        return GET(url, headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseListing(response)

    override fun getFilterList(): AnimeFilterList =
        AnimeFilterList(
            SectionFilter(),
            MainSortFilter(),
            KedouSortFilter(),
            KedouCategoryFilter(),
        )

    private class SectionFilter : AnimeFilter.Select<String>(
        "セクション",
        arrayOf("全部", "91视频", "蝌蚪", "精品"),
    ) {
        fun section(): String = arrayOf("all", "main", "kedou", "vod")[state]
    }

    private class MainSortFilter : AnimeFilter.Select<String>(
        "91视频ランキング（セクション=全部/91视频・キーワードなし時）",
        arrayOf(
            // Site labels, translated: 当前最热 / 本月最热 / 上月最热 /
            // 最近得分 / 本月讨论 / 本月收藏 / 收藏最多 / 最近加精.
            "指定なし（HD）", "最新", "今一番人気", "今月一番人気", "先月一番人気",
            "最近の高評価", "今月のコメント数", "今月のお気に入り数",
            "お気に入り最多", "最近の注目",
        ),
    ) {
        fun slug(): String = arrayOf(
            "", "latest", "hot-list", "top-list", "top-last",
            "recent-rating", "month-discuss", "top-favorite",
            "most-favorite", "recent-favorite",
        )[state]
    }

    private class KedouSortFilter : AnimeFilter.Select<String>(
        "蝌蚪ソート（セクション=蝌蚪・カテゴリなし時）",
        arrayOf("指定なし（高評価）", "人気", "最新"),
    ) {
        fun path(): String = arrayOf("", "most-popular", "latest-updates")[state]
    }

    private class KedouCategoryFilter : AnimeFilter.Select<String>(
        "蝌蚪カテゴリ（セクション=蝌蚪・キーワードなし時）",
        KEDOU_CATEGORIES.map { it.first }.toTypedArray(),
    ) {
        fun slug(): String = KEDOU_CATEGORIES[state].second
    }

    // ============================== Details ==============================

    override fun animeDetailsParse(response: Response): SAnime {
        val document = response.asJsoup()
        return SAnime.create().apply {
            title = document.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: document.title().substringBefore(" - ").substringBefore(" | ").trim()
            // NOTE: no thumbnail_url here on purpose: keep the listing
            // thumbnail (poster swaps have rendered blank in the app
            // for other sources).
            description = document.selectFirst("meta[property=og:description]")?.attr("content")
                ?.trim()?.takeIf { it.isNotBlank() && it != title }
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
        val stream = DATA_SRC_REGEX.find(html)?.groupValues?.get(1)
            ?.replace("&amp;", "&")
            ?: return emptyList()
        val quality = if (stream.contains(".mp4")) "MP4" else "HLS"
        return listOf(Video(stream, quality, stream))
    }

    companion object {
        private val DETAIL_REGEX = Regex(
            """/video/view(?:hd)?/[0-9a-f]+|/videos/view/\d+/|/vod/view/[A-Za-z0-9]+""",
        )
        private val BG_URL_REGEX = Regex("""background-image:\s*url\(['"]?([^'")]+)['"]?\)""")
        private val DATA_SRC_REGEX = Regex("""<video[^>]+data-src="(https?://[^"]+?\.(?:m3u8|mp4)[^"]*)"""")

        // Kedou section categories (verified 2026-11-30).
        private val KEDOU_CATEGORIES = listOf(
            "指定なし" to "",
            "Anime" to "anime",
            "Chinese" to "chinese",
            "Europe-America" to "europe-america",
            "Fornication" to "fornication",
            "Gangbang" to "gangbang",
            "Guodong" to "guodong",
            "HD" to "hd",
            "Homosexual" to "homosexual",
            "Huangjia" to "huangjia",
            "Japan-Korea" to "japan-korea",
            "Jijin" to "jijin",
            "Jingdong" to "jingdong",
            "Madou" to "madou",
            "Mitao" to "mitao",
            "Pixelated" to "pixelated",
            "SM" to "sm",
            "Swag" to "swag",
            "Tianmei" to "tianmei",
            "Tuzi" to "tuzi",
            "Unpixelated" to "unpixelated",
            "Xingkong" to "xingkong",
        )
    }
}
