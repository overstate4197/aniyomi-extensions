package eu.kanade.tachiyomi.animeextension.all.tokyomotion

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
 * TokyoMotion — www.tokyomotion.net, a ClipShare-style UGC tube.
 * Browsing lives under /videos (categories are /videos/<slug>),
 * with sorts as ?o= and paging as ?page=; search is the site's
 * /search form. A video page's HTML5 player lists its streams as
 * <source src="/vsrc/<sd|hd>/<hash>"> tags; each /vsrc/ URL
 * redirects to a signed CDN MP4 that refuses requests without a
 * Referer, so the resolved URL is handed to the player together
 * with the page Referer.
 */
class Tokyomotion : AnimeHttpSource() {

    override val name = "Tokyomotion"

    override val baseUrl = "https://www.tokyomotion.net"

    override val lang = "all"

    override val supportsLatest = true

    private val noRedirectClient by lazy {
        client.newBuilder().followRedirects(false).build()
    }

    // ============================== Popular / Latest ==============================

    override fun popularAnimeRequest(page: Int): Request =
        GET(browseUrl(null, "mv", page), headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseListing(response)

    override fun latestUpdatesRequest(page: Int): Request =
        GET(browseUrl(null, "mr", page), headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseListing(response)

    // ============================== Search ==============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        if (query.isNotBlank()) {
            return GET(searchUrl(query.trim(), page), headers)
        }
        // The site's tags are plain search terms (its /tags cloud
        // links straight to /search), so a selected tag runs as a
        // keyword search and wins over the category/sort browse.
        val tag = filters.filterIsInstance<TagFilter>().firstOrNull()
            ?.tag()?.takeIf { it.isNotBlank() }
        if (tag != null) {
            return GET(searchUrl(tag, page), headers)
        }
        val category = filters.filterIsInstance<CategoryFilter>().firstOrNull()
            ?.slug()?.takeIf { it.isNotBlank() }
        val sort = filters.filterIsInstance<SortFilter>().firstOrNull()
            ?.sortBy()?.takeIf { it.isNotBlank() }
        return GET(browseUrl(category, sort, page), headers)
    }

    private fun searchUrl(query: String, page: Int): String =
        "$baseUrl/search".toHttpUrl().newBuilder()
            .addQueryParameter("search_query", query)
            .addQueryParameter("search_type", "videos")
            .addQueryParameter("type", "public")
            .addQueryParameter("page", page.toString())
            .build()
            .toString()

    override fun searchAnimeParse(response: Response): AnimesPage = parseListing(response)

    private fun browseUrl(category: String?, sort: String?, page: Int): String {
        val path = if (category != null) "/videos/$category" else "/videos"
        val builder = "$baseUrl$path".toHttpUrl().newBuilder()
        if (!sort.isNullOrBlank()) builder.addQueryParameter("o", sort)
        builder.addQueryParameter("page", page.toString())
        return builder.build().toString()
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
            val title = img.attr("title").ifBlank { img.attr("alt") }
                .ifBlank { anchor.attr("title") }
                .ifBlank { anchor.text() }
            if (title.isBlank()) return@forEach
            anime += SAnime.create().apply {
                this.title = title
                // Store only the canonical /video/<id>/ path:
                // slugs are user-typed and can carry raw
                // full-width spaces and other characters that
                // corrupt the address when the app reassembles
                // it (a doubled-domain URL was seen on-device).
                // The site redirects the bare ID path to the
                // canonical slug URL.
                url = "/video/$id/"
                thumbnail_url = thumbFrom(img)
            }
        }
        val currentPage = response.request.url.queryParameter("page")
            ?.toIntOrNull() ?: 1
        val hasNext = document.select("a[href]").any { a ->
            val p = PAGE_PARAM_REGEX.find(a.attr("abs:href"))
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
        return SAnime.create().apply {
            title = document.selectFirst("meta[property=og:title]")?.attr("content")
                ?.substringBefore(" | ")?.trim().orEmpty()
            thumbnail_url = document.selectFirst("meta[property=og:image]")
                ?.attr("content")?.takeIf { it.isNotBlank() }
                ?.let { if (it.startsWith("//")) "https:$it" else it }
            val uploader = document.selectFirst("a[href^=/user/]")
            if (uploader != null) {
                author = uploader.text().trim()
                    .ifBlank { uploader.attr("abs:href").substringAfter("/user/").trimEnd('/') }
            }
            // The page carries the video's tags as og:video:tag
            // meta tags (the site's own tag row under the player
            // links each one to a search). As genre entries they
            // become tappable chips in the app that run the same
            // search. Tagless videos emit empty entries only.
            val tags = document.select("meta[property=video:tag]")
                .map { it.attr("content").trim() }
                .filter { it.isNotBlank() }
                .distinct()
            if (tags.isNotEmpty()) genre = tags.joinToString(", ")
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val title = document.selectFirst("meta[property=og:title]")
            ?.attr("content")?.ifBlank { null } ?: "Video"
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
        val document = response.asJsoup()
        val pageUrl = response.request.url.toString()
        val sources = document.select("source[src*=/vsrc/]")
            .map { it.attr("abs:src") to it.attr("title").ifBlank { "Video" } }
            .distinctBy { it.first }
            // HD first, then SD, then anything else.
            .sortedBy { (QUALITY_ORDER[it.second.uppercase()] ?: 9) }
        val videos = sources.map { (src, label) ->
            val resolved = resolveFileUrl(src, pageUrl)
            Video(resolved, label, resolved, playbackHeaders(pageUrl))
        }
        // The site advertises an HD <source> even for videos whose
        // HD file was never encoded: its CDN URL answers 404, and
        // with HD sorted first the player fails before SD is ever
        // tried. Probe each resolved URL with a 1-byte range
        // request and drop the dead ones; if every probe fails
        // (transient error), keep the unfiltered list.
        val playable = videos.filter { isPlayable(it) }
        return playable.ifEmpty { videos }
    }

    private fun isPlayable(video: Video): Boolean {
        val url = video.videoUrl ?: return false
        val request = Request.Builder()
            .url(url)
            .headers(video.headers ?: headers)
            .header("Range", "bytes=0-0")
            .get()
            .build()
        return runCatching {
            client.newCall(request).execute().use { it.isSuccessful }
        }.getOrDefault(false)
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

    /** The /vsrc/ URLs answer with a redirect to the signed CDN
     *  file; the player gets the final URL directly. */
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
        TagFilter(),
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

    /** The site's popular tags (its /tags cloud, deduplicated).
     *  Index 0 is the empty "no tag" entry; labels double as the
     *  search terms because tag browsing is a keyword search. */
    private class TagFilter : AnimeFilter.Select<String>(
        "タグ",
        TAGS.map { it.ifBlank { "なし" } }.toTypedArray(),
    ) {
        fun tag(): String = TAGS[state]
    }

    companion object {
        private val CATEGORIES = listOf(
            "なし" to "",
            "Amateur" to "amateur",
            "Asian" to "asian",
            "Euro" to "euro",
            "Hentai" to "hentai",
            "Homemade" to "homemade",
            "JAV" to "jav",
            "Pissing" to "pissing",
            "Voyeur" to "voyeur",
            "Webcam" to "webcam",
        )
        private val TAGS = listOf(
            "",
            "1",
            "AV",
            "Amateur",
            "Anime",
            "BBW",
            "Bigtits",
            "Black",
            "COs",
            "Cam",
            "Cam4free",
            "Candid",
            "Cock",
            "Cowgirl",
            "Cumshot",
            "Dickflash",
            "Encoxada",
            "FC2",
            "Fetish",
            "For",
            "Fucking",
            "German",
            "Girl",
            "Hairy",
            "Handjob",
            "JAV",
            "JD",
            "Japan",
            "Japanese",
            "LIVE",
            "LTX",
            "Latina",
            "Lc",
            "Made",
            "Massage",
            "My",
            "NTR",
            "New",
            "Osaka",
            "POV",
            "PVT",
            "Solo",
            "Street",
            "TOY",
            "Teen",
            "Young",
            "a",
            "anal",
            "asian",
            "ass",
            "babe",
            "bdsm",
            "big",
            "blonde",
            "blowjob",
            "boobs",
            "brunette",
            "bus",
            "cams",
            "cosplay",
            "couple",
            "creampie",
            "cum",
            "cute",
            "danish",
            "dildo",
            "doggystyle",
            "ebony",
            "exposed",
            "fantia",
            "female",
            "fingering",
            "fuck",
            "girls",
            "granny",
            "hardcore",
            "home",
            "homemade",
            "hot",
            "huge",
            "in",
            "interracial",
            "jk",
            "korean",
            "lesbian",
            "livechat",
            "masturbate",
            "masturbating",
            "masturbation",
            "mature",
            "milf",
            "mixed",
            "mobiles",
            "mom",
            "myfans",
            "naughty",
            "orgasm",
            "outdoor",
            "paizuri",
            "piss",
            "pussy",
            "reality",
            "rough",
            "sex",
            "sexy",
            "shemale",
            "stockings",
            "sucking",
            "tabo07",
            "tcamme",
            "tcams",
            "tcamsme",
            "tiktok",
            "tits",
            "to",
            "trans",
            "transwoman",
            "voyeur",
            "vtuber",
            "webcam",
            "wife",
            "wrestling",
            "xfans",
            "xxx",
            "いたずら",
            "おしっこ",
            "おっぱい",
            "お市尻",
            "みーたん",
            "アナル",
            "エステ",
            "オナニー",
            "カップル",
            "セックス",
            "ディルド",
            "ハメ撮り",
            "バック",
            "パイパン",
            "パンツ",
            "フェチ",
            "フェラ",
            "フェラチオ",
            "マッサージ",
            "モザイク破壊",
            "モーションアニメ",
            "ライブチャット",
            "レズ",
            "中出し",
            "乳首",
            "個人撮影",
            "個撮",
            "剛毛",
            "口内射精",
            "変態",
            "妊婦",
            "射精",
            "巨乳",
            "手コキ",
            "手マン",
            "日本",
            "日本人",
            "有料",
            "有料ライブ",
            "未処理",
            "本垢を探せ",
            "母乳",
            "毛深い",
            "流出",
            "潮吹き",
            "無",
            "無修正",
            "熟女",
            "爆乳",
            "生ハメ",
            "痴かん",
            "種付け",
            "素人",
            "美乳",
            "美女",
            "自慰",
            "超乳",
            "足",
            "陰毛",
            "隠し撮り",
            "電車",
            "露出",
            "顔出し",
            "顔射",
        )
        private val SORTS = listOf(
            "サイト既定" to "",
            "最新" to "mr",
            "人気・全期間" to "mv",
            "視聴中" to "bw",
            "高評価" to "tr",
            "お気に入り数" to "tf",
            "コメント数" to "md",
            "長い順" to "lg",
        )
        private val ID_REGEX = Regex("""/video/(\d+)""")
        private val PAGE_PARAM_REGEX = Regex("""[?&]page=(\d+)""")
        private val QUALITY_ORDER = mapOf("HD" to 0, "SD" to 1)
        private const val DEFAULT_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    }
}
