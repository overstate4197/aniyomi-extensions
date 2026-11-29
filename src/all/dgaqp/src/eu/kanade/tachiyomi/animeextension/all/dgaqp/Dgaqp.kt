package eu.kanade.tachiyomi.animeextension.all.dgaqp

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
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Dgaqp (dgaqp.com) — Chinese-language Japanese AV streaming site.
 *
 * URL layout:
 *  - video page: /video/<id>.html
 *  - latest:     /new/ then /new/<page>/
 *  - popular:    /hot/999/ (all-time top list, 9 entries, no paging)
 *  - search:     /search/<query>/ then /search/<query>/<page>/
 *  - sections:   /censored/ /uncensored/ /decensored/ /zhsubtitle/ /xrated/
 *  - filters:    /tag/<name>/ /studio/<slug>/ /star/<name>/ (all paged
 *                the same way, 48 entries per page)
 *
 * Playback: the video page carries an encrypted config in
 * `var __PAGE__PARAMS__="<hex>"`. The last 32 chars are the XOR key for
 * the rest; the decoded JSON holds player.embedUrl with a `token`.
 * The token's last 10 chars are a decimal suffix; the XOR key for the
 * remaining hex body is md5(suffix)[8..24) reversed. The decoded JSON
 * is { stream, poster, id, host, title, url } — `stream` is the m3u8.
 * This mirrors the site's own common-1.0.js / embed-v3.js logic.
 *
 * Note: one of the stream CDNs (cdn2020) answered 404 to every direct
 * request from the sandbox and to a bare browser navigation, so the
 * video is handed to the player with the embed page as Referer (what
 * the site's own player sends). On-device verification is pending.
 */
class Dgaqp : AnimeHttpSource() {

    override val name = "Dgaqp"

    override val baseUrl = "https://dgaqp.com"

    override val lang = "all"

    override val supportsLatest = true

    // ============================== Listing ==============================

    override fun popularAnimeRequest(page: Int): Request =
        GET("$baseUrl/hot/999/", headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseListing(response)

    override fun latestUpdatesRequest(page: Int): Request =
        GET(pagedUrl(listOf("new"), page), headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseListing(response)

    /** Builds https://dgaqp.com/<segments>/ with /<page>/ appended when page > 1. */
    private fun pagedUrl(segments: List<String>, page: Int): String {
        val builder: HttpUrl.Builder = baseUrl.toHttpUrl().newBuilder()
        segments.forEach { builder.addPathSegment(it) }
        builder.addPathSegment("")
        if (page > 1) {
            builder.addPathSegment(page.toString())
            builder.addPathSegment("")
        }
        return builder.build().toString()
    }

    private fun parseListing(response: Response): AnimesPage {
        val document = response.asJsoup()
        val seen = mutableSetOf<String>()
        val anime = document.select("div.listing-video").mapNotNull { item ->
            val link = item.selectFirst("a.video-title")
                ?: item.selectFirst("div.video-thumb a[href]") ?: return@mapNotNull null
            val href = link.attr("abs:href")
            val id = VIDEO_ID_REGEX.find(href)?.groupValues?.get(1) ?: return@mapNotNull null
            if (!seen.add(id)) return@mapNotNull null
            val title = link.attr("title").ifBlank { link.text().trim() }
            SAnime.create().apply {
                setUrlWithoutDomain(href)
                this.title = title.ifBlank { "Video $id" }
                thumbnail_url = item.selectFirst("img")?.attr("abs:src")
                    ?.takeIf { it.startsWith("http") }
            }
        }
        // Full pages hold 48 entries; a full page implies there may be more.
        return AnimesPage(anime, anime.size >= 48)
    }

    // ============================== Search ==============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        // Filters browse their own listings; the site has no combined
        // search, so the first selected filter (in this order) wins.
        val section = filters.filterIsInstance<SectionFilter>().firstOrNull()?.value().orEmpty()
        if (section.isNotEmpty()) return GET(pagedUrl(listOf(section), page), headers)
        val tag = filters.filterIsInstance<TagFilter>().firstOrNull()?.value().orEmpty()
        if (tag.isNotEmpty()) return GET(pagedUrl(listOf("tag", tag), page), headers)
        val studio = filters.filterIsInstance<StudioFilter>().firstOrNull()?.value().orEmpty()
        if (studio.isNotEmpty()) return GET(pagedUrl(listOf("studio", studio), page), headers)
        val star = filters.filterIsInstance<StarFilter>().firstOrNull()?.value().orEmpty()
        if (star.isNotEmpty()) return GET(pagedUrl(listOf("star", star), page), headers)
        return GET(pagedUrl(listOf("search", query.trim()), page), headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseListing(response)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        SectionFilter(),
        TagFilter(),
        StudioFilter(),
        StarFilter(),
    )

    private class SectionFilter : AnimeFilter.Select<String>(
        "セクション",
        SECTIONS.map { it.first }.toTypedArray(),
    ) {
        fun value(): String = SECTIONS[state].second
    }

    private class TagFilter : AnimeFilter.Select<String>(
        "タグ",
        TAGS.toTypedArray(),
    ) {
        fun value(): String = if (state == 0) "" else TAGS[state]
    }

    private class StudioFilter : AnimeFilter.Select<String>(
        "スタジオ",
        STUDIOS.map { it.first }.toTypedArray(),
    ) {
        fun value(): String = STUDIOS[state].second
    }

    private class StarFilter : AnimeFilter.Select<String>(
        "女優",
        STARS.toTypedArray(),
    ) {
        fun value(): String = if (state == 0) "" else STARS[state]
    }

    // ============================== Details ==============================

    override fun animeDetailsParse(response: Response): SAnime {
        val document = response.asJsoup()
        return SAnime.create().apply {
            title = document.selectFirst("h1")?.text()?.trim()
                ?: document.selectFirst("meta[property=og:title]")?.attr("content")
                    ?.substringBefore(" - ")?.trim()
                ?: ""
            // NOTE: no thumbnail_url here on purpose: keep the listing
            // thumbnail (the og:image poster can render blank in the app).
            description = document.selectFirst("meta[name=description]")?.attr("content")
                ?.trim()?.takeIf { it.isNotBlank() }
            // The site has no per-video tag/star/studio metadata.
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
        val params = PARAMS_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()
        if (params.length <= 32) return emptyList()
        val embedUrl = runCatching {
            val configJson = xorDecodeHex(params.dropLast(32), params.takeLast(32))
            JSONObject(configJson).getJSONObject("player").getString("embedUrl")
        }.getOrNull() ?: return emptyList()
        val stream = runCatching {
            val token = embedUrl.substringAfter("token=")
            val suffix = token.takeLast(10)
            val key = md5Hex(suffix).substring(8, 24).reversed()
            val streamJson = xorDecodeHex(token.dropLast(10), key)
            JSONObject(streamJson).getString("stream")
        }.getOrNull() ?: return emptyList()
        // The site's player loads the stream from inside the embed page,
        // so send that page as Referer (one CDN 404s bare requests).
        val videoHeaders: Headers = headers.newBuilder()
            .set("Referer", embedUrl)
            .set("Origin", baseUrl)
            .build()
        return listOf(Video(stream, "Video", stream, videoHeaders))
    }

    /** XOR-decodes a hex string with the key's chars cycling per byte. */
    private fun xorDecodeHex(encHex: String, key: String): String {
        val bytes = ByteArray(encHex.length / 2)
        for (i in bytes.indices) {
            val b = encHex.substring(i * 2, i * 2 + 2).toInt(16)
            bytes[i] = (b xor key[i % key.length].code).toByte()
        }
        return String(bytes, Charsets.UTF_8)
    }

    private fun md5Hex(text: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private val VIDEO_ID_REGEX = Regex("""/video/(\d+)\.html""")
        private val PARAMS_REGEX = Regex("""__PAGE__PARAMS__\s*=\s*"([0-9a-fA-F]+)"""")

        // Site sections (label to path segment), verified 2026-11-29.
        private val SECTIONS = listOf(
            "指定なし" to "",
            "有码" to "censored",
            "无码" to "uncensored",
            "无码破解" to "decensored",
            "中文字幕" to "zhsubtitle",
            "三级片" to "xrated",
        )

        // All tags from https://dgaqp.com/alltags/ (verified 2026-11-29).
        private val TAGS = listOf(
            "指定なし",
            "中出", "巨乳", "人妻", "美少女", "素人", "高潮", "美女", "诱惑",
            "性感", "学生", "熟女", "乱伦", "SM", "调教", "制服", "口交",
            "抽插", "自慰", "内射", "淫荡", "少妇", "做爱", "大学生", "按摩",
            "3P", "极品", "淫乱", "美乳", "丝袜", "女神", "模特", "情侣",
            "无套", "清纯", "肥臀", "黑丝", "高潮抽搐", "大奶", "小穴", "母子乱伦",
            "丰满", "女上位", "痉挛", "巨臀", "变态", "肉便器", "淫语", "颜射",
            "长腿", "爆乳", "潮吹", "爆操",
        )

        // Studios from the site menu (label to slug), verified 2026-11-29.
        private val STUDIOS = listOf(
            "指定なし" to "",
            "10Musume" to "10musume",
            "1Pondo" to "1pondo",
            "Alice Japan" to "alice-japan",
            "Attackers" to "attackers",
            "AVS Collector's Edition" to "avs-collectors-edition",
            "Caribbeancom" to "caribbeancom",
            "Center Village" to "center-village",
            "Das!" to "das",
            "E-Body" to "e-body",
            "Faleno" to "faleno",
            "FC2" to "fc2",
            "Heyzo" to "heyzo",
            "h.m.p" to "hmp",
            "Honnaka" to "honnaka",
            "Idea Pocket" to "idea-pocket",
            "K.M.Produce" to "k-m-produce",
            "kawaii" to "kawaii",
            "Madonna" to "madonna",
            "Momotaro" to "momotaro",
            "Moodyz" to "moodyz",
            "Natural High" to "natural-high",
            "Oppai" to "oppai",
            "Pacopacomama" to "pacopacomama",
            "Planet Plus" to "planet-plus",
            "Premium" to "premium",
            "Prestige" to "prestige",
            "S1 No.1 Style" to "s1-no1-style",
            "SOD Create" to "sod-create",
            "Star Paradise" to "star-paradise",
            "Super Model Media" to "super-model-media",
            "Tameike Goro" to "tameike-goro",
            "Tokyo Hot" to "tokyo-hot",
            "Venus" to "venus",
            "Wanz Factory" to "wanz-factory",
        )

        // Top stars from https://dgaqp.com/allstars/ (verified 2026-11-29).
        private val STARS = listOf(
            "指定なし",
            "三上悠亚", "波多野结衣", "明日花绮罗", "桃谷绘里香", "吉泽明步", "大桥未久",
            "苍井空", "桥本有菜", "冲田杏梨", "神木丽", "铃原爱蜜莉", "天海翼",
            "JULIA", "深田咏美", "泷泽萝拉", "前田香织", "椎名由奈", "麻生希",
            "冬月枫", "宇都宫紫苑", "藤浦惠", "樱井步", "香椎莉娅", "仁科百华",
            "爱尺有沙", "濑亚美莉", "北条麻妃", "早乙女露依", "桃乃木香奈", "芦名尤莉亚",
            "小泽玛利亚", "佐佐木明希", "石黑京香", "小早川怜子", "大槻响", "沙月芽衣",
            "水谷心音", "森泽佳奈", "美谷朱里", "白石茉莉奈", "雨宫琴音",
        )
    }
}
