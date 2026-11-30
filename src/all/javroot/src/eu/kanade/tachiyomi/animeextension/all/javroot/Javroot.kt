package eu.kanade.tachiyomi.animeextension.all.javroot

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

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
 * Zone-3 covers are AES-128-ECB encrypted JPEGs on
 * img.dd.bcdfga.com (the site decrypts them in a Web Worker);
 * animeDetailsParse decodes the opened title's cover inline.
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
            // NOTE: zones 1/2 set no thumbnail_url here on purpose:
            // keep the listing thumbnail (same cover as og:image).
            // Zone 3 is the exception: its covers are AES-encrypted
            // (see decryptedCoverDataUri), so decode the cover inline
            // for the details screen and the library.
            val ogImage = document.selectFirst("meta[property=og:image]")
                ?.attr("content").orEmpty()
            if (ogImage.contains("bcdfga.com")) {
                thumbnail_url = runCatching {
                    decryptedCoverDataUri(ogImage)
                }.getOrNull()
            }
            status = SAnime.COMPLETED
        }
    }

    /**
     * Zone 3's cover CDN (img.dd.bcdfga.com) serves every cover as
     * an AES-128-ECB (NoPadding) encrypted JPEG. The site's own
     * /template/PicWor.js decrypts them in a Web Worker for the
     * browser (key hardcoded there); the app's image loader cannot
     * decode the raw ciphertext, so zone-3 covers never render from
     * their URL — verified on-device 2026-11-30 (in-app fetch
     * returns 200 with non-image bytes) and by decrypting a cover
     * off-device into a valid 800x538 JPEG. Listing cards keep the
     * raw URL (decoding 24 covers per page is too heavy); this
     * decodes the single cover of the opened title instead.
     */
    private fun decryptedCoverDataUri(url: String): String? {
        val cipherBytes = client.newCall(GET(url, headers)).execute()
            .use { it.body.bytes() }
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(COVER_KEY.toByteArray(Charsets.UTF_8), "AES"),
        )
        val plain = cipher.doFinal(cipherBytes)
        // Trim the zero padding after the JPEG end-of-image marker.
        var end = plain.size
        for (i in plain.size - 2 downTo 0) {
            if (plain[i] == 0xFF.toByte() && plain[i + 1] == 0xD9.toByte()) {
                end = i + 2
                break
            }
        }
        val bitmap = BitmapFactory.decodeByteArray(plain, 0, end)
            ?: return null
        val scaled = if (bitmap.width > COVER_WIDTH) {
            Bitmap.createScaledBitmap(
                bitmap,
                COVER_WIDTH,
                (bitmap.height * COVER_WIDTH.toFloat() / bitmap.width)
                    .toInt().coerceAtLeast(1),
                true,
            )
        } else {
            bitmap
        }
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 78, out)
        return "data:image/jpeg;base64," +
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    // ============================== Episodes ==============================

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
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
        // Zone-3 cover AES key, hardcoded in the site's PicWor.js.
        private const val COVER_KEY = "Jui7X#cdleN^3eZb"
        private const val COVER_WIDTH = 300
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
