package eu.kanade.tachiyomi.animeextension.all.porn78

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.lib.unpacker.Unpacker
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.util.asJsoup
import okhttp3.FormBody
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import java.net.URLEncoder

/**
 * Porn78 (porn78.info) — custom PHP download-catalog site whose
 * "Watch Online" path is streamable. The nyaa.porn78.info subsite
 * runs the same system (see the Nyaa78 source, same code).
 *
 * URL layout (the /en/ prefix is the UI language; IDs are shared):
 *  - latest:  /en/video/index, paged /en/video/index/page/<n>
 *  - popular: /en/video/index/sort/30hot, paged .../page/<n>
 *    (also real, verified 2026-11-30: sort/90hot and sort/hot —
 *    the all-time list; every other <n>hot value silently falls
 *    back to the latest listing, so they are NOT offered)
 *  - types:   /en/video/index/type/<slug>, paged .../page/<n>
 *  - search:  /en/video/index/search/<q>, paged .../page/<n>
 *    (out-of-range search pages return 404 on the site itself)
 *  - cards:   ul#portfolio > li.work, 30 per page; title from
 *    img[itemprop=image] alt, thumbnail from its src as-is.
 *  - detail:  /en/video/detail/id/<11-char id>/title/<...>; the
 *    canonical video id used by the APIs is the first 8 chars,
 *    also present as the hidden input #videoId.
 *
 * Playback chain (the site's own JS flow, no reCAPTCHA, no login;
 * only the *download* link API is reCAPTCHA-gated and unused here):
 *  1. POST /en/Video/GetLookOnlineAllLinks with form videoId=<id>
 *     and header X-Requested-With: XMLHttpRequest (without it the
 *     endpoint returns an empty body). Needs the PHPSESSID cookie,
 *     which the shared client picks up from the detail page fetch.
 *     -> JSON [{fileName, olLink}] — one entry per file, so packs
 *     become multiple episodes.
 *  2. GET olLink -> wrapper page with <iframe src="mixdrop.top/e/…">
 *     (an ad iframe precedes it; only mixdrop/mxdrop hosts match).
 *  3. GET the embed (redirects to mxdrop.click) -> its classic
 *     Dean Edwards packed script unpacks to MDCore.wurl, a signed
 *     direct MP4 on *.mxcontent.net.
 *
 * Caveat: the signed MP4 is bound to the issuing IP and expires in
 * hours. From this sandbox (rotating egress IP) the final file
 * returns 403, so end-to-end playback could not be verified here;
 * on a real device the whole chain runs from one IP, like the
 * site's own player. The URL is resolved at playback time.
 */
open class Porn78 : AnimeHttpSource() {

    override val name = "Porn78"

    override val baseUrl = "https://porn78.info"

    override val lang = "all"

    override val supportsLatest = true

    open val types: List<Pair<String, String>> = TYPES

    // ============================== Listing ==============================

    override fun popularAnimeRequest(page: Int): Request =
        GET(paged("$baseUrl/en/video/index/sort/30hot", page), headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseListing(response)

    override fun latestUpdatesRequest(page: Int): Request =
        GET(paged("$baseUrl/en/video/index", page), headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseListing(response)

    private fun paged(base: String, page: Int): String =
        if (page <= 1) base else "$base/page/$page"

    private fun parseListing(response: Response): AnimesPage {
        val document = response.asJsoup()
        val seen = mutableSetOf<String>()
        val anime = document.select("ul#portfolio > li.work").mapNotNull { card ->
            val link = card.selectFirst("h5[itemprop=name] a")
                ?: card.selectFirst("a.hotLink")
                ?: return@mapNotNull null
            val href = link.attr("abs:href")
            if (!href.contains("/video/detail/id/")) return@mapNotNull null
            if (!seen.add(href)) return@mapNotNull null
            val img = card.selectFirst("img[itemprop=image]")
            val title = img?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
                ?: link.text().trim().takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            SAnime.create().apply {
                setUrlWithoutDomain(href)
                this.title = title
                thumbnail_url = img?.attr("abs:src")?.takeIf { it.startsWith("http") }
            }
        }
        return AnimesPage(anime, anime.size >= 30)
    }

    // ============================== Search ==============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val type = filters.filterIsInstance<TypeFilter>().firstOrNull()
            ?.slug(types).orEmpty()
        if (type.isNotEmpty()) {
            return GET(paged("$baseUrl/en/video/index/type/$type", page), headers)
        }
        val sort = filters.filterIsInstance<SortFilter>().firstOrNull()?.value().orEmpty()
        if (sort.isNotEmpty() && query.isBlank()) {
            return GET(paged("$baseUrl/en/video/index/sort/$sort", page), headers)
        }
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        return GET(paged("$baseUrl/en/video/index/search/$q", page), headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseListing(response)

    override fun getFilterList(): AnimeFilterList =
        AnimeFilterList(TypeFilter(types), SortFilter())

    private class SortFilter : AnimeFilter.Select<String>(
        "並び替え（タイプ未選択・キーワードなし時）",
        arrayOf("指定なし", "人気・30日", "人気・90日", "人気・全期間"),
    ) {
        fun value(): String = arrayOf("", "30hot", "90hot", "hot")[state]
    }

    protected class TypeFilter(
        private val types: List<Pair<String, String>>,
    ) : AnimeFilter.Select<String>(
        "タイプ",
        types.map { it.first }.toTypedArray(),
    ) {
        fun slug(list: List<Pair<String, String>>): String = list[state].second
    }

    // ============================== Details ==============================

    override fun animeDetailsParse(response: Response): SAnime {
        val document = response.asJsoup()
        return SAnime.create().apply {
            title = document.selectFirst("h1[itemprop=name]")?.text()?.trim()
                ?: document.title().substringBefore(" - ").trim()
            // NOTE: no thumbnail_url here on purpose: keep the listing
            // thumbnail (poster swaps have rendered blank in the app
            // for other sources).
            val desc = document.selectFirst("p[itemprop=description]")?.text()?.trim()
            description = desc?.takeIf { it.isNotBlank() }
            genre = desc?.let { GENRE_REGEX.find(it)?.groupValues?.get(1) }
                ?.split("｜", "|")
                ?.map { it.trim() }
                ?.filter { it.isNotBlank() }
                ?.joinToString(", ")
                ?.takeIf { it.isNotBlank() }
            status = SAnime.COMPLETED
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val detailPath = response.request.url.encodedPath
        val videoId = document.selectFirst("input#videoId")?.attr("value")?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: DETAIL_ID_REGEX.find(detailPath)?.groupValues?.get(1)?.take(8)
            ?: return emptyList()
        val links = fetchLinksRetrying(videoId, detailPath)
        if (links.isEmpty()) {
            return listOf(
                SEpisode.create().apply {
                    name = "Video"
                    episode_number = 1f
                    url = detailPath
                },
            )
        }
        return links.mapIndexed { i, (fileName, olLink) ->
            SEpisode.create().apply {
                name = fileName.removeSuffix(".mp4").ifBlank { "Video ${i + 1}" }
                episode_number = (i + 1).toFloat()
                url = olLink.removePrefix(baseUrl)
            }
        }
    }

    private fun fetchOnlineLinks(videoId: String): List<Pair<String, String>> {
        val ajaxHeaders = headers.newBuilder()
            .set("X-Requested-With", "XMLHttpRequest")
            .build()
        val body = FormBody.Builder().add("videoId", videoId).build()
        val json = runCatching {
            client.newCall(POST("$baseUrl/en/Video/GetLookOnlineAllLinks", ajaxHeaders, body))
                .execute().use { it.body.string() }
        }.getOrNull() ?: return emptyList()
        val array = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { i ->
            val item = array.optJSONObject(i) ?: return@mapNotNull null
            val olLink = item.optString("olLink")
            if (!olLink.startsWith("http")) return@mapNotNull null
            item.optString("fileName") to olLink
        }
    }

    /**
     * The watch-links API sometimes answers [] even for videos that
     * do have online links (confirmed on-device 2026-11-30 via the
     * v14.3 diagnostic build: HTTP 200, body "[]", for a post whose
     * links the same API returned minutes later once its detail page
     * had been loaded from the same client). The links appear to be
     * generated/primed by a detail-page load in the requesting
     * session and can lag behind it, so on an empty answer this
     * reloads the detail page through the same client and retries
     * the POST a few times with short pauses.
     */
    private fun fetchLinksRetrying(
        videoId: String,
        detailPath: String?,
    ): List<Pair<String, String>> {
        var links = fetchOnlineLinks(videoId)
        if (links.isNotEmpty()) return links
        repeat(3) {
            if (detailPath != null) {
                runCatching {
                    client.newCall(GET(baseUrl + detailPath, headers)).execute()
                        .use { it.body.string() }
                }
            }
            runCatching { Thread.sleep(2500) }
            links = fetchOnlineLinks(videoId)
            if (links.isNotEmpty()) return links
        }
        return links
    }

    /**
     * Radix-aware Dean Edwards unpacker for the mixdrop player page.
     *
     * The shared [Unpacker] always decodes tokens as radix 62, but
     * mixdrop packs with a much smaller radix (10 in every sampled
     * page), which scrambles every dictionary index >= 10 and hides
     * MDCore.wurl — that was the v14.1 "No available videos" bug,
     * confirmed against a real page (radix 10, 29 words: radix-aware
     * decoding yields the wurl, radix-62 yields nothing). This reads
     * the radix and dictionary from the packed call itself and only
     * rewrites tokens whose digits are all valid in that radix.
     */
    private fun unpackPacked(html: String): String {
        val out = StringBuilder()
        for (match in PACKED_REGEX.findAll(html)) {
            val payload = match.groupValues[1].replace("\\'", "'")
            val radix = match.groupValues[2].toIntOrNull() ?: continue
            if (radix < 2) continue
            val words = match.groupValues[4].replace("\\'", "'").split('|')
            out.append(
                TOKEN_REGEX.replace(payload) { m ->
                    var index = 0
                    var valid = true
                    for (ch in m.value) {
                        val digit = when (ch) {
                            in '0'..'9' -> ch - '0'
                            in 'a'..'z' -> ch - 'a' + 10
                            in 'A'..'Z' -> ch - 'A' + 36
                            else -> -1
                        }
                        if (digit < 0 || digit >= radix) {
                            valid = false
                            break
                        }
                        index = index * radix + digit
                    }
                    if (valid && index < words.size && words[index].isNotEmpty()) {
                        words[index]
                    } else {
                        m.value
                    }
                },
            )
        }
        return out.toString()
    }

    // ============================== Videos ==============================

    override fun videoListRequest(episode: SEpisode): Request =
        GET(baseUrl + episode.url, headers)

    override fun videoListParse(response: Response): List<Video> {
        var html = response.body.string()
        // Episodes normally point at the /video/online/ wrapper page,
        // but the fallback episode points at the detail page: resolve
        // the chain from there. (The detail page mentions "mixdrop"
        // in plain text, so test for the iframe itself, not the word.)
        var wrapperUrl = response.request.url.toString()
        var embedUrl = IFRAME_REGEX.find(html)?.groupValues?.get(1)
        if (embedUrl == null) {
            val videoId = VIDEO_ID_INPUT_REGEX.find(html)?.groupValues?.get(1)
                ?: return emptyList()
            val detailPath = response.request.url.encodedPath
            val first = fetchLinksRetrying(videoId, detailPath).firstOrNull()
                ?: return emptyList()
            val wrapper = runCatching {
                client.newCall(GET(first.second, headers)).execute()
            }.getOrNull() ?: return emptyList()
            wrapperUrl = wrapper.request.url.toString()
            html = wrapper.use { it.body.string() }
            embedUrl = IFRAME_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()
        }
        // Mixdrop serves the real player page (the packed script
        // carrying MDCore.wurl) only when the embed request sends
        // the wrapper page as Referer; without it the page has no
        // wurl at all (verified 2026-11-30 both ways: with Referer
        // the page holds the packed script, without it does not).
        // Sending no Referer here was the "episode named right but
        // No available videos" bug through v14.4.
        val embedHeaders = headers.newBuilder()
            .set("Referer", wrapperUrl)
            .build()
        val embedResponse = runCatching {
            client.newCall(GET(embedUrl, embedHeaders)).execute()
        }.getOrNull() ?: return emptyList()
        val embedPageUrl = embedResponse.request.url.toString()
        val embedHtml = embedResponse.use { it.body.string() }
        val wurl = WURL_REGEX.find(unpackPacked(embedHtml))?.groupValues?.get(1)
            ?: runCatching { Unpacker.unpack(embedHtml) }
                .getOrNull()?.let { WURL_REGEX.find(it)?.groupValues?.get(1) }
            ?: WURL_REGEX.find(embedHtml)?.groupValues?.get(1)
            ?: return emptyList()
        val stream = if (wurl.startsWith("//")) "https:$wurl" else wurl
        val videoHeaders = headers.newBuilder()
            .set("Referer", embedPageUrl)
            .build()
        return listOf(Video(stream, "MP4", stream, videoHeaders))
    }

    companion object {
        private val DETAIL_ID_REGEX = Regex("""/video/detail/id/([A-Za-z0-9]+)""")
        private val VIDEO_ID_INPUT_REGEX = Regex("""id="videoId"[^>]*value="([^"]+)"""")
        private val GENRE_REGEX = Regex("""(?:类型|類型)\s*[:：]\s*([^\n]+)""")
        private val IFRAME_REGEX = Regex("""<iframe[^>]+src="(https?://[^"]*(?:mixdrop|mxdrop)[^"]*)"""")
        private val WURL_REGEX = Regex("""MDCore\.wurl\s*=\s*"(//[^"]+?\.mp4[^"]*)"""")
        private val PACKED_REGEX = Regex(
            """\}\('((?:[^'\\]|\\.)*)',(\d+),(\d+),'((?:[^'\\]|\\.)*)'\.split\('\|'\),0,\{\}\)\)""",
            RegexOption.DOT_MATCHES_ALL,
        )
        private val TOKEN_REGEX = Regex("""\w+""")

        // Content types from the site navigation (verified 2026-11-30).
        val TYPES = listOf(
            "指定なし" to "",
            "VR3D" to "vr3d",
            "Chinese Subtitle" to "chinese-subtitle",
            "Chinese Subtitle (Censored)" to "chinese-subtitle-censored",
            "Chinese Subtitle (Uncensored)" to "chinese-subtitle-uncensored",
            "Censored" to "censored",
            "Uncensored" to "uncensored",
            "Idols" to "idols",
        )
    }
}
