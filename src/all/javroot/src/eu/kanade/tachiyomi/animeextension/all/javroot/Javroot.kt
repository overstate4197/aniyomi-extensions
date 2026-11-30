package eu.kanade.tachiyomi.animeextension.all.javroot

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.net.URLEncoder

/**
 * Javroot (javroot.com) — Maccms v10, custom "mtav" theme.
 *
 * The catalog is split into three parallel zones (types):
 * 22 视频一区 / 23 视频二区 / 24 测试三区.
 *  - latest:  /vod/show/id/<zone>/page/<n>/        (time order)
 *  - popular: /vod/show/by/hits/id/<zone>/page/<n>/
 *  - classes: /vod/show/class/<name>/id/1/page/<n>/ (16 classes)
 *  - search:  /vod/search/page/<n>/wd/<query>/     (8 per page)
 * Latest/Popular default to zone 22; the zone and class filters
 * apply to keyword-less browsing from the search screen.
 *
 * Cards come in two templates, both normalized to the detail URL
 * /vod/detail/id/<id>/:
 *  (a) div.video-img-box — play links /vod/play/id/<id>/sid/1/nid/1/,
 *      cover in img[data-cover], title in h6.title a
 *  (b) article.post-grid — detail link with img.lazyload[data-src],
 *      title in the img alt
 * Listings carry 24 cards per page.
 *
 * Playback: the play page /vod/play/id/<id>/sid/1/nid/1/ holds
 * `var uul = '...'` in its static HTML:
 *  - token form: the stream is
 *    https://cc.xn--zoomm.com/film_m3u8/<token>=.m3u8
 *    (an AES-128 encrypted HLS; key and segments verified fetchable
 *    without Referer — the player handles AES-128 HLS natively)
 *  - direct form: uul is a full m3u8 URL with a decoy suffix the
 *    site's JS strips; everything past ".m3u8" is dropped here.
 */
class Javroot : AnimeHttpSource() {

    override val name = "Javroot"

    override val baseUrl = "https://javroot.com"

    override val lang = "all"

    override val supportsLatest = true

    // ============================== Listing ==============================

    override fun popularAnimeRequest(page: Int): Request =
        GET("$baseUrl/vod/show/by/hits/id/$DEFAULT_ZONE/page/$page/", headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseListing(response, 24)

    override fun latestUpdatesRequest(page: Int): Request =
        GET("$baseUrl/vod/show/id/$DEFAULT_ZONE/page/$page/", headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseListing(response, 24)

    private fun parseListing(response: Response, pageSize: Int): AnimesPage {
        val document = response.asJsoup()
        val seen = mutableSetOf<String>()
        val anime = mutableListOf<SAnime>()

        // Template (a): div.video-img-box
        document.select("div.video-img-box").forEach { card ->
            val link = card.selectFirst("a[href*=/vod/play/id/]")
                ?: card.selectFirst("a[href*=/vod/detail/id/]")
                ?: return@forEach
            val id = ID_REGEX.find(link.attr("abs:href"))?.groupValues?.get(1)
                ?: return@forEach
            if (!seen.add(id)) return@forEach
            val title = card.selectFirst("h6.title a")?.text()?.trim()
                ?: card.selectFirst("h2.entry-title a")?.attr("title")?.trim()
                ?: card.selectFirst("img")?.attr("alt")?.trim()
                ?: return@forEach
            if (title.isBlank()) return@forEach
            val img = card.selectFirst("img")
            val thumb = img?.attr("abs:data-cover")?.takeIf { it.startsWith("http") }
                ?: img?.attr("abs:src")?.substringBefore("?")
                    ?.takeIf { it.startsWith("http") }
            anime += SAnime.create().apply {
                url = "/vod/detail/id/$id/"
                this.title = title
                thumbnail_url = thumb
            }
        }

        // Template (b): article.post-grid
        document.select("article.post-grid").forEach { card ->
            val link = card.selectFirst("a[href*=/vod/detail/id/]")
                ?: card.selectFirst("a[href*=/vod/play/id/]")
                ?: return@forEach
            val id = ID_REGEX.find(link.attr("abs:href"))?.groupValues?.get(1)
                ?: return@forEach
            if (!seen.add(id)) return@forEach
            val img = card.selectFirst("img")
            val title = img?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
                ?: card.selectFirst("a[title]")?.attr("title")?.trim()
                ?: return@forEach
            val thumb = img?.attr("abs:data-src")?.takeIf { it.startsWith("http") }
                ?: img?.attr("abs:src")?.takeIf { it.startsWith("http") }
            anime += SAnime.create().apply {
                url = "/vod/detail/id/$id/"
                this.title = title
                thumbnail_url = thumb
            }
        }

        return AnimesPage(anime, anime.size >= pageSize)
    }

    // ============================== Search ==============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val q = query.trim()
        if (q.isNotEmpty()) {
            val enc = URLEncoder.encode(q, "UTF-8")
            return GET("$baseUrl/vod/search/page/$page/wd/$enc/", headers)
        }
        val clazz = filters.filterIsInstance<ClassFilter>().firstOrNull()?.name().orEmpty()
        if (clazz.isNotEmpty()) {
            val enc = URLEncoder.encode(clazz, "UTF-8")
            return GET("$baseUrl/vod/show/class/$enc/id/1/page/$page/", headers)
        }
        val zone = filters.filterIsInstance<ZoneFilter>().firstOrNull()?.zone() ?: DEFAULT_ZONE
        val by = filters.filterIsInstance<SortFilter>().firstOrNull()?.by().orEmpty()
        return if (by.isEmpty()) {
            GET("$baseUrl/vod/show/id/$zone/page/$page/", headers)
        } else {
            GET("$baseUrl/vod/show/by/$by/id/$zone/page/$page/", headers)
        }
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        val isSearch = response.request.url.encodedPath.contains("/vod/search/")
        return parseListing(response, if (isSearch) 8 else 24)
    }

    override fun getFilterList(): AnimeFilterList =
        AnimeFilterList(ZoneFilter(), SortFilter(), ClassFilter())

    private class SortFilter : AnimeFilter.Select<String>(
        "並び替え（キーワードなし時）",
        arrayOf("新着順", "人気・全期間", "人気・今日", "人気・今週", "人気・今月"),
    ) {
        // Maccms sort fields; hits_day / hits_week / hits_month each
        // return a distinct period ranking (verified 2026-11-30).
        fun by(): String = arrayOf("", "hits", "hits_day", "hits_week", "hits_month")[state]
    }

    private class ZoneFilter : AnimeFilter.Select<String>(
        "ゾーン（キーワードなし時）",
        arrayOf("视频一区", "视频二区", "测试三区"),
    ) {
        fun zone(): Int = intArrayOf(22, 23, 24)[state]
    }

    private class ClassFilter : AnimeFilter.Select<String>(
        "分類（キーワードなし時）",
        CLASSES.toTypedArray(),
    ) {
        fun name(): String = if (state == 0) "" else CLASSES[state]
    }

    // ============================== Details ==============================

    override fun animeDetailsParse(response: Response): SAnime {
        val document = response.asJsoup()
        return SAnime.create().apply {
            title = document.selectFirst("h1.entry-title")?.text()?.trim()
                ?: document.title().substringBefore(" - ").trim()
            // NOTE: no thumbnail_url here on purpose: keep the listing
            // thumbnail (it is the same cover as og:image anyway).
            status = SAnime.COMPLETED
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        // TEMP DIAGNOSTIC (v14.2, remove once resolved): zone-3 covers
        // live on img.dd.bcdfga.com, which serves them as
        // application/octet-stream, and they never render in the app
        // even though the listing parser extracts them fine (verified
        // off-device against the real page). For titles whose
        // og:image sits on that host, probe the image from inside
        // the app and surface the result as an error message.
        val ogImage = document.selectFirst("meta[property=og:image]")
            ?.attr("content").orEmpty()
        if (ogImage.contains("bcdfga.com")) {
            throw RuntimeException(diagnoseZone3Thumb(ogImage))
        }
        val seen = mutableSetOf<String>()
        val episodes = document.select("a[href*=/vod/play/id/]").mapNotNull { link ->
            val href = link.attr("abs:href")
            val match = PLAY_REGEX.find(href) ?: return@mapNotNull null
            if (!seen.add(href)) return@mapNotNull null
            val nid = match.groupValues[3].toIntOrNull() ?: 1
            SEpisode.create().apply {
                name = "第${nid}集"
                episode_number = nid.toFloat()
                url = href.removePrefix(baseUrl)
            }
        }
        if (episodes.isNotEmpty()) return episodes.sortedBy { it.episode_number }
        val id = ID_REGEX.find(response.request.url.toString())?.groupValues?.get(1)
            ?: return emptyList()
        return listOf(
            SEpisode.create().apply {
                name = "Video"
                episode_number = 1f
                url = "/vod/play/id/$id/sid/1/nid/1/"
            },
        )
    }

    /** TEMP DIAGNOSTIC (v14.2): see episodeListParse. Reports what
     *  the listing parser extracts for zone 3 right now, plus how an
     *  in-app fetch of the cover itself answers via the source
     *  client and via a bare OkHttp client. */
    private fun diagnoseZone3Thumb(imgUrl: String): String {
        val out = StringBuilder("JRDBG img=")
            .append(imgUrl.substringAfter("://").take(56))
        runCatching {
            val listing = client.newCall(
                GET("$baseUrl/vod/show/id/24/page/1/", headers),
            ).execute().use { it.asJsoup() }
            val thumb = listing.selectFirst("div.video-img-box")
                ?.selectFirst("img")?.attr("abs:data-cover")
            out.append(" | parse: ").append(thumb?.take(56) ?: "none")
        }.onFailure {
            out.append(" | parse ERR: ").append(it.message?.take(56))
        }
        out.append(" | srcClient: ")
            .append(probeImage(client, GET(imgUrl, headers)))
        out.append(" | bareClient: ")
            .append(probeImage(OkHttpClient(), Request.Builder().url(imgUrl).build()))
        return out.toString()
    }

    private fun probeImage(httpClient: OkHttpClient, request: Request): String =
        runCatching {
            httpClient.newCall(request).execute().use { resp ->
                val bytes = resp.body.bytes()
                val head = bytes.take(4).joinToString(" ") { "%02X".format(it) }
                "code=${resp.code} type=${resp.header("Content-Type")} " +
                    "bytes=${bytes.size} head=$head"
            }
        }.getOrElse {
            "ERR ${it.javaClass.simpleName}: ${it.message?.take(72)}"
        }

    // ============================== Videos ==============================

    override fun videoListRequest(episode: SEpisode): Request =
        GET(baseUrl + episode.url, headers)

    override fun videoListParse(response: Response): List<Video> {
        val html = response.body.string()
        val uul = UUL_REGEX.find(html)?.groupValues?.get(1)?.trim()
            ?: return emptyList()
        val stream = if (uul.startsWith("http")) {
            val end = uul.indexOf(".m3u8")
            if (end < 0) return emptyList()
            uul.substring(0, end + 5)
        } else {
            val token = uul.trimEnd('=')
            if (token.isBlank()) return emptyList()
            "https://cc.xn--zoomm.com/film_m3u8/$token=.m3u8"
        }
        return listOf(Video(stream, "Video", stream))
    }

    companion object {
        private const val DEFAULT_ZONE = 22
        private val ID_REGEX = Regex("""/vod/(?:detail|play)/id/(\d+)""")
        private val PLAY_REGEX = Regex("""/vod/play/id/(\d+)/sid/(\d+)/nid/(\d+)""")
        private val UUL_REGEX = Regex("""var\s+uul\s*=\s*'([^']+)'""")

        // Maccms classes under type 1 (verified 2026-11-30).
        private val CLASSES = listOf(
            "指定なし",
            "国产自拍",
            "国产主播",
            "国产裸聊",
            "亚洲情色",
            "中文字幕",
            "欧美性爱",
            "卡通动画",
            "制服诱惑",
            "丝袜长腿",
            "少女萝莉",
            "女同性恋",
            "巨乳美乳",
            "熟女人妻",
            "无码专区",
            "强奸乱伦",
            "重口色情",
        )
    }
}
