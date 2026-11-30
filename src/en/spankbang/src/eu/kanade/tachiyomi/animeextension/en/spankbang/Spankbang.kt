package eu.kanade.tachiyomi.animeextension.en.spankbang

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
import okhttp3.Headers
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Element

class Spankbang : AnimeHttpSource() {

    override val name = "SpankBang"

    override val baseUrl = "https://spankbang.com"

    override val lang = "en"

    override val supportsLatest = true

    // Cookies that skip the age / consent interstitials.
    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add(
            "Cookie",
            "age_pass=1; cookie_consent_required=0; show_cookie_consent_modal=0; " +
                "av=simple:True:True; backend_version=main; media_layout=four-col; country=US",
        )

    // ============================== Popular / Latest / Search ==============================

    override fun popularAnimeRequest(page: Int): Request = GET(listUrl("trending_videos", page), headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseListing(response)

    override fun latestUpdatesRequest(page: Int): Request = GET(listUrl("new_videos", page), headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseListing(response)

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        // Selected tags browse their tag pages instead of searching.
        // Two tags combine into one /s/ query (the site ANDs the terms).
        val slugs = listOf(
            filters.filterIsInstance<TagFilter>().firstOrNull()?.slug().orEmpty(),
            filters.filterIsInstance<Tag2Filter>().firstOrNull()?.slug().orEmpty(),
        ).filter { it.isNotEmpty() }.distinct()
        if (slugs.isNotEmpty()) {
            return GET("$baseUrl/s/${slugs.joinToString("+")}/$page/?o=all", headers)
        }
        val period = filters.filterIsInstance<SortFilter>().firstOrNull()?.period().orEmpty()
        if (query.isBlank() && period.isNotEmpty()) {
            val suffix = if (period == "all") "" else "?p=$period"
            val url = if (page <= 1) {
                "$baseUrl/most_popular/$suffix"
            } else {
                "$baseUrl/most_popular/$page/$suffix"
            }
            return GET(url, headers)
        }
        val encoded = query.trim().replace(" ", "+")
        return GET("$baseUrl/s/$encoded/$page/?o=all", headers)
    }

    override fun getFilterList(): AnimeFilterList =
        AnimeFilterList(TagFilter(), Tag2Filter(), SortFilter())

    private class SortFilter : AnimeFilter.Select<String>(
        "人気ランキング（タグなし・キーワードなし時）",
        arrayOf("指定なし", "全期間", "今日", "今週", "今月", "今年"),
    ) {
        // /most_popular/ with the site's own Date filter (?p=),
        // confirmed in the device browser 2026-11-30 (the VM is
        // Cloudflare-blocked). The site's "today" list showed no
        // videos at check time; week/month/year did.
        fun period(): String = arrayOf("", "all", "d", "w", "m", "y")[state]
    }

    private class TagFilter : AnimeFilter.Select<String>(
        "タグ",
        TAGS.map { it.first }.toTypedArray(),
    ) {
        fun slug(): String = TAGS[state].second
    }

    private class Tag2Filter : AnimeFilter.Select<String>(
        "タグ2",
        TAGS.map { it.first }.toTypedArray(),
    ) {
        fun slug(): String = TAGS[state].second
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseListing(response)

    private fun listUrl(section: String, page: Int): String = if (page <= 1) {
        "$baseUrl/$section/"
    } else {
        "$baseUrl/$section/$page/"
    }

    private fun parseListing(response: Response): AnimesPage {
        val document = response.asJsoup()
        val items = document.select("div[data-testid=video-item]")
            .filterNot { item ->
                item.parents().any { parent ->
                    parent.hasClass("js-forced-layout") ||
                        parent.attr("data-testid") == "header-video-dropdown" ||
                        parent.tagName() == "header" ||
                        parent.tagName() == "nav"
                }
            }
            .mapNotNull { it.toAnime() }
            .distinctBy { it.url }
        val hasNextPage = document.select("div.pagination li.next a[href]").isNotEmpty()
        return AnimesPage(items, hasNextPage)
    }

    private fun Element.toAnime(): SAnime? {
        val link = selectFirst("a[href*='/video/'], a[href*='/play/']") ?: return null
        val href = link.attr("abs:href")
        if (href.isBlank()) return null

        val img = selectFirst("img")
        val rawTitle = img?.attr("alt")?.takeIf { it.isNotBlank() }
            ?: selectFirst("a.n, .n, .v-title, .title, h1, h2, h3, h4")?.text()?.takeIf { it.isNotBlank() }
            ?: link.attr("title")
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null

        val poster = img?.let { image ->
            sequenceOf(
                image.attr("data-src"),
                image.attr("data-srcset").substringBefore(" "),
                image.attr("srcset").substringBefore(" "),
                image.attr("data-thumb"),
                image.attr("src"),
            ).firstOrNull { it.isNotBlank() && !it.startsWith("data:") }
        }

        return SAnime.create().apply {
            setUrlWithoutDomain(href)
            this.title = title
            thumbnail_url = poster
        }
    }

    private fun cleanTitle(raw: String): String = raw.trim()
        .removePrefix("Watch ")
        .substringBefore(" - SpankBang")
        .substringBefore(" - Free Porn")
        .trim()

    // ============================== Details ==============================

    override fun animeDetailsParse(response: Response): SAnime {
        val document = response.asJsoup()
        return SAnime.create().apply {
            title = cleanTitle(
                document.selectFirst("h1[title]")?.attr("title")
                    ?: document.selectFirst("h1")?.text()
                    ?: document.selectFirst("meta[property=og:title]")?.attr("content")
                    ?: document.title(),
            )
            thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")
                ?: document.selectFirst("div#video_container video")?.attr("poster")
            description = document.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
            genre = extractTags(document).joinToString().ifBlank { null }
            // The uploader is a /profile/<name> link under the player.
            author = document.select("a[href*='/profile/']")
                .map { it.text().trim() }
                .firstOrNull { it.isNotBlank() }
            artist = document.select("a[href*='/pornstar/']")
                .map { it.text().trim() }
                .filter { it.isNotBlank() }
                .distinct()
                .joinToString()
                .ifBlank { null }
            status = SAnime.COMPLETED
        }
    }

    /**
     * The video's tags are a pill row of /s/<slug>/ links between the H1
     * title and the player. Collect those anchors in document order,
     * stopping at the player container.
     */
    private fun extractTags(document: org.jsoup.nodes.Document): List<String> {
        val body = document.body() ?: return emptyList()
        val tags = mutableListOf<String>()
        var pastTitle = false
        for (element in body.allElements) {
            if (element.tagName() == "h1") {
                pastTitle = true
                continue
            }
            if (!pastTitle) continue
            if (element.tagName() == "video" ||
                element.id().contains("video_container")
            ) {
                break
            }
            if (element.tagName() == "a" && TAG_HREF_REGEX.matches(element.attr("href"))) {
                val text = element.text().trim()
                if (text.isNotBlank()) tags += text
            }
        }
        return tags.distinct()
    }

    // ============================== Episodes ==============================

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        return listOf(
            SEpisode.create().apply {
                name = "Video"
                episode_number = 1F
                setUrlWithoutDomain(document.location())
            },
        )
    }

    // ============================== Videos ==============================

    override fun videoListParse(response: Response): List<Video> {
        val document = response.asJsoup()
        val html = document.html()
        val pageUrl = document.location()
        val videoHeaders = headers.newBuilder()
            .set("Referer", pageUrl)
            .build()

        val videos = mutableListOf<Video>()
        val seen = mutableSetOf<String>()

        fun add(rawUrl: String, qualityHint: String) {
            val url = rawUrl.replace("\\/", "/").trim()
            if (!url.startsWith("http") || !seen.add(url)) return
            videos += Video(url, qualityLabel(url, qualityHint), url, videoHeaders)
        }

        // 1. stream_url_<quality> JavaScript variables
        Regex("""stream_url_([a-zA-Z0-9_-]+)\s*=\s*['"]([^'"]+)['"]""")
            .findAll(html)
            .forEach { add(it.groupValues[2], it.groupValues[1]) }

        // 2. <video> source elements
        document.select("div#video_container video > source, video > source").forEach { source ->
            val src = source.attr("src")
            if (src.isNotBlank()) {
                val quality = source.attr("label").ifBlank { source.attr("data-quality") }
                add(src, quality)
            }
        }

        // 3. stream_data style quality maps: '720p': ['https://...'] or '720p': 'https://...'
        Regex("""['"](4k|2160p|1080p|720p|480p|320p|240p)['"]\s*:\s*\[?\s*['"](https?://[^'"]+)['"]""")
            .findAll(html)
            .forEach { add(it.groupValues[2], it.groupValues[1]) }

        // 4. Any HLS playlist URLs in the page
        Regex("""https?://[^"'\s\\]+\.m3u8[^"'\s\\]*""")
            .findAll(html)
            .forEach { add(it.value, "HLS") }

        // 5. Fallback: stream key API
        if (videos.isEmpty()) {
            val streamKey = Regex("""data-streamkey\s*=\s*['"]([^'"]+)['"]""").find(html)?.groupValues?.get(1)
                ?: document.selectFirst("[data-streamkey]")?.attr("data-streamkey")
            if (!streamKey.isNullOrBlank()) {
                runCatching {
                    val body = FormBody.Builder()
                        .add("id", streamKey)
                        .add("data", "0")
                        .build()
                    val request = POST(
                        "$baseUrl/api/videos/stream",
                        headers.newBuilder()
                            .set("Referer", pageUrl)
                            .set("X-Requested-With", "XMLHttpRequest")
                            .build(),
                        body,
                    )
                    val json = JSONObject(client.newCall(request).execute().body.string())
                    val keys = json.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        when (val value = json.opt(key)) {
                            is JSONArray -> {
                                for (i in 0 until value.length()) {
                                    add(value.optString(i), key)
                                }
                            }
                            is String -> add(value, key)
                        }
                    }
                }
            }
        }

        return videos
    }

    private fun qualityLabel(url: String, hint: String): String {
        val normalized = hint.trim().lowercase()
        return when {
            normalized.contains("m3u8") || normalized == "hls" || url.contains(".m3u8") -> "HLS"
            normalized == "4k" || normalized.contains("2160") -> "2160p"
            normalized.matches(Regex("""\d{3,4}p?""")) -> {
                val digits = normalized.trimEnd('p')
                "${digits}p"
            }
            else -> hint.ifBlank { "Video" }
        }
    }

    override fun List<Video>.sort(): List<Video> = sortedByDescending { video ->
        Regex("""(\d+)p""").find(video.quality)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    companion object {
        private val TAG_HREF_REGEX = Regex("^/s/[^/]+/$")

        // Top tags from https://spankbang.com/categories (2026-11-29).
        // The site has ~1,900 tags; these are the leading ones.
        private val TAGS = listOf(
            "指定なし" to "",
            "3d" to "3d",
            "Amateur" to "amateur",
            "Amwf" to "amwf",
            "Anal" to "anal",
            "Angela White" to "angela+white",
            "Anime" to "anime",
            "Asian" to "asian",
            "Asmr" to "asmr",
            "Ava Addams" to "ava+addams",
            "Babe" to "babe",
            "Bbc" to "bbc",
            "Bbw" to "bbw",
            "Big Ass" to "big+ass",
            "Big Dick" to "big+dick",
            "Big Tits" to "big+tits",
            "Blacked" to "blacked",
            "Blonde" to "blonde",
            "Blowjob" to "blowjob",
            "Bondage" to "bondage",
            "Brunette" to "brunette",
            "Cam" to "cam",
            "Casting" to "casting",
            "Chinese" to "chinese",
            "Compilation" to "compilation",
            "Cosplay" to "cosplay",
            "Creampie" to "creampie",
            "Cuckold" to "cuckold",
            "Cumshot" to "cumshot",
            "Deep Throat" to "deep+throat",
            "Dp" to "dp",
            "Ebony" to "ebony",
            "Eroge" to "eroge",
            "Fc2" to "fc2",
            "Fc2ppv" to "fc2ppv",
            "Feet" to "feet",
            "Femdom" to "femdom",
            "Fetish" to "fetish",
            "Fisting" to "fisting",
            "Foot Worship" to "foot+worship",
            "Footjob" to "footjob",
            "Gangbang" to "gangbang",
            "Gay" to "gay",
            "Giantess" to "giantess",
            "Groupsex" to "groupsex",
            "Handjob" to "handjob",
            "Hardcore" to "hardcore",
            "Hentai" to "hentai",
            "Hentai Anime" to "hentai+anime",
            "Hmv" to "hmv",
            "Homemade" to "homemade",
            "Indian" to "indian",
            "Interracial" to "interracial",
            "Japanese" to "japanese",
            "Jav" to "jav",
            "Jk" to "jk",
            "Joi" to "joi",
            "Korean" to "korean",
            "Korean Bj" to "korean+bj",
            "Lana Rhoades" to "lana+rhoades",
            "Latina" to "latina",
            "Lena Paul" to "lena+paul",
            "Lesbian" to "lesbian",
            "Massage" to "massage",
            "Masturbation" to "masturbation",
            "Mature" to "mature",
            "Milf" to "milf",
            "Mind Control" to "mind+control",
            "Mmd" to "mmd",
            "Onlyfans" to "onlyfans",
            "Pawg" to "pawg",
            "Pmv" to "pmv",
            "Pov" to "pov",
            "Public" to "public",
            "Redhead" to "redhead",
            "Sara Jay" to "sara+jay",
            "Sexmex" to "sexmex",
            "Shemale" to "shemale",
            "Small Tits" to "small+tits",
            "Solo" to "solo",
            "Spanking" to "spanking",
            "Squirt" to "squirt",
            "Ssbbw" to "ssbbw",
            "Stepmom" to "stepmom",
            "Striptease" to "striptease",
            "Teen (18+)" to "teen",
            "Thai" to "thai",
            "Threesome" to "threesome",
            "Tickling" to "tickling",
            "Toy" to "toy",
            "Uncensored" to "uncensored",
            "Verified Creators" to "verified+creators",
            "Vintage" to "vintage",
            "Violet Myers" to "violet+myers",
            "Vr" to "vr",
            "Woodman Casting" to "woodman+casting",
            "Wrestling" to "wrestling",
        )
    }
}
