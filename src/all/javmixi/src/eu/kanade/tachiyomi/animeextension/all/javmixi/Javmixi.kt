package eu.kanade.tachiyomi.animeextension.all.javmixi

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.lib.unpacker.Unpacker
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.jsoup.nodes.Document
import kotlin.random.Random

class Javmixi : AnimeHttpSource() {

    override val name = "JavMixi"

    override val baseUrl = "https://jav-mixi.cc"

    override val lang = "all"

    override val supportsLatest = true

    // ============================== Popular / Latest / Search ==============================

    override fun popularAnimeRequest(page: Int): Request = GET(listUrl(page), headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseListing(response)

    override fun latestUpdatesRequest(page: Int): Request = GET(listUrl(page), headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseListing(response)

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        // A selected category browses that category instead of searching.
        val slug = filters.filterIsInstance<CategoryFilter>().firstOrNull()?.slug().orEmpty()
        if (slug.isNotEmpty()) {
            val url = if (page <= 1) {
                "$baseUrl/category/$slug/"
            } else {
                "$baseUrl/category/$slug/page/$page/"
            }
            return GET(url, headers)
        }
        val encoded = query.trim().replace(" ", "+")
        val url = if (page <= 1) {
            "$baseUrl/?s=$encoded"
        } else {
            "$baseUrl/page/$page/?s=$encoded"
        }
        return GET(url, headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseListing(response)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(CategoryFilter())

    private class CategoryFilter : AnimeFilter.Select<String>(
        "カテゴリ",
        CATEGORIES.map { it.first }.toTypedArray(),
    ) {
        fun slug(): String = CATEGORIES[state].second
    }

    private fun listUrl(page: Int): String = if (page <= 1) "$baseUrl/" else "$baseUrl/page/$page/"

    private fun parseListing(response: Response): AnimesPage {
        val document = response.asJsoup()
        val items = document.select("article.movie-card").mapNotNull { card ->
            val link = card.selectFirst("a.movie-thumb") ?: return@mapNotNull null
            val href = link.attr("abs:href")
            if (href.isBlank()) return@mapNotNull null
            val title = card.selectFirst("h2 a")?.text()?.trim()
                ?: link.attr("aria-label").trim()
            if (title.isBlank()) return@mapNotNull null
            SAnime.create().apply {
                setUrlWithoutDomain(href)
                this.title = title
                thumbnail_url = card.selectFirst("a.movie-thumb img")?.attr("abs:src")
            }
        }.distinctBy { it.url }
        val hasNextPage = document.select("a.next.page-numbers").isNotEmpty()
        return AnimesPage(items, hasNextPage)
    }

    // ============================== Details ==============================

    override fun animeDetailsParse(response: Response): SAnime {
        val document = response.asJsoup()
        return SAnime.create().apply {
            title = (
                document.selectFirst("meta[property=og:title]")?.attr("content")
                    ?: document.selectFirst("h1")?.text()
                    ?: document.title()
                )
                .substringBefore(" – JAV-MIXI.CC")
                .substringBefore(" - JAV-MIXI.CC")
                .trim()
            thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")
            description = buildDescription(document)
            genre = document.select("a[href*='/category/'], a[href*='/tag/']")
                .map { it.text().trim() }
                .filter { it.isNotBlank() }
                .distinct()
                .joinToString()
            status = SAnime.COMPLETED
        }
    }

    // ============================== Episodes ==============================

    /** og:description plus the page's "Video content includes" box. */
    private fun buildDescription(document: Document): String? {
        val sections = mutableListOf<String>()
        document.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
            ?.takeIf { it.isNotBlank() }
            ?.let { sections += it }
        val titles = parseContentTitles(document)
        if (titles.isNotEmpty()) {
            val lines = titles.entries.sortedBy { it.key }
                .joinToString("\n") { (index, title) -> "Title ${index + 1}: $title" }
            sections += "Video content includes:\n$lines"
        }
        return sections.joinToString("\n\n").ifBlank { null }
    }

    /** "Video content includes" box: maps part index (0-based) to its title. */
    private fun parseContentTitles(document: Document): Map<Int, String> {
        val box = document.selectFirst("div.video-info-box") ?: return emptyMap()
        val result = mutableMapOf<Int, String>()
        for (line in box.select("> div")) {
            val match = TITLE_LINE_REGEX.find(line.text().trim()) ?: continue
            val number = match.groupValues[1].toIntOrNull() ?: continue
            val title = match.groupValues[2].trim()
            if (title.isNotBlank()) result[number - 1] = title
        }
        return result
    }

    /**
     * The post page carries a `javhd-player-data` JSON blob:
     * a list of servers, each with numbered episode (part) embeds.
     * Every part × server pair becomes one episode so the server can be
     * picked straight from the episode list; the part/server indexes are
     * passed to [videoListParse] through query markers on the episode URL.
     */
    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val parts = parsePlayerData(document)
        if (parts.isEmpty()) {
            return listOf(
                SEpisode.create().apply {
                    name = "Video"
                    episode_number = 1F
                    setUrlWithoutDomain(document.location())
                },
            )
        }
        val titles = parseContentTitles(document)
        val separator = if (document.location().contains('?')) "&" else "?"
        val episodes = mutableListOf<SEpisode>()
        parts.forEachIndexed { partIndex, part ->
            val title = titles[partIndex]
                ?: if (parts.size == 1) "Video" else "パート${part.label}"
            part.streams.forEachIndexed { serverIndex, (serverName, _) ->
                episodes += SEpisode.create().apply {
                    name = if (part.streams.size == 1) {
                        title
                    } else {
                        "$title（${serverName.removePrefix("SERVER ").trim()}）"
                    }
                    episode_number = (episodes.size + 1).toFloat()
                    setUrlWithoutDomain(
                        document.location() + separator +
                            EPISODE_MARKER + "=" + partIndex +
                            "&" + SERVER_MARKER + "=" + serverIndex,
                    )
                }
            }
        }
        // Diagnostic: surface the first embed's resolution result in
        // the episode name so it can be read without opening the player.
        val firstStream = parts.firstOrNull()?.streams?.firstOrNull()
        if (firstStream != null && episodes.isNotEmpty()) {
            val diag = runCatching {
                resolveEmbed(firstStream.second, firstStream.first)
                    .firstOrNull()?.quality
            }.getOrNull()
            if (diag != null) {
                episodes[0].name = diag + " | " + episodes[0].name
            }
        }
        return episodes
    }

    private data class Part(val label: String, val streams: List<Pair<String, String>>)

    /** Returns the post's parts; each part holds (server name, embed URL) pairs. */
    private fun parsePlayerData(document: Document): List<Part> {
        val script = document.selectFirst("script.javhd-player-data") ?: return emptyList()
        val text = script.data().ifBlank { script.html() }
        if (text.isBlank()) return emptyList()
        return runCatching {
            val servers = JSONArray(text)
            val byIndex = sortedMapOf<Int, MutableList<Pair<String, String>>>()
            val labels = mutableMapOf<Int, String>()
            for (s in 0 until servers.length()) {
                val server = servers.getJSONObject(s)
                val serverName = server.optString("name").ifBlank { "Server ${s + 1}" }
                val episodes = server.optJSONArray("episodes") ?: continue
                for (e in 0 until episodes.length()) {
                    val episode = episodes.getJSONObject(e)
                    val url = episode.optString("url")
                    if (url.isBlank()) continue
                    byIndex.getOrPut(e) { mutableListOf() } += serverName to url
                    labels[e] = episode.optString("label").ifBlank { (e + 1).toString() }
                }
            }
            byIndex.map { (index, streams) -> Part(labels[index] ?: (index + 1).toString(), streams) }
        }.getOrElse { emptyList() }
    }

    // ============================== Videos ==============================

    override fun videoListParse(response: Response): List<Video> {
        val document = response.asJsoup()

        // Multi-part posts: resolve the requested part; when a server was
        // picked in the episode list, resolve only that server's embed.
        val partIndex = response.request.url.queryParameter(EPISODE_MARKER)?.toIntOrNull()
        val serverIndex = response.request.url.queryParameter(SERVER_MARKER)?.toIntOrNull()
        val parts = parsePlayerData(document)
        if (partIndex != null && parts.isNotEmpty()) {
            val part = parts.getOrNull(partIndex) ?: return emptyList()
            val targets = if (serverIndex != null) {
                listOfNotNull(part.streams.getOrNull(serverIndex))
            } else {
                part.streams
            }
            val resolved = targets.flatMap { (serverName, embedUrl) ->
                runCatching { resolveEmbed(embedUrl, serverName) }.getOrElse { emptyList() }
            }
            if (resolved.isNotEmpty() || serverIndex == null) return resolved
            // The chosen server returned nothing (e.g. its player sits
            // behind a human-verification gate): fall back to the part's
            // other servers, which carry the same video.
            return part.streams.filterIndexed { index, _ -> index != serverIndex }
                .flatMap { (serverName, embedUrl) ->
                    runCatching { resolveEmbed(embedUrl, serverName) }.getOrElse { emptyList() }
                }
        }

        val embeds = linkedSetOf<String>()
        document.selectFirst("meta[property=og:video]")?.attr("content")
            ?.takeIf { it.isNotBlank() }
            ?.let { embeds += it }
        document.select("iframe[src]").forEach { iframe ->
            val src = iframe.attr("abs:src")
            if (src.contains("/e/") || src.contains("/embed")) embeds += src
        }
        document.select("a[href]").forEach { anchor ->
            val href = anchor.attr("abs:href")
            if (EMBED_PATH_REGEX.containsMatchIn(href)) embeds += href
        }

        return embeds.flatMap { embedUrl ->
            runCatching { resolveEmbed(embedUrl) }.getOrElse { emptyList() }
        }
    }

    private fun resolveEmbed(embedUrl: String, label: String? = null): List<Video> {
        val host = embedUrl.toHttpUrl().host
        val embedHeaders = headers.newBuilder()
            .set("Referer", "$baseUrl/")
            .build()
        val response = client.newCall(GET(embedUrl, embedHeaders)).execute()
        val html = response.body.string()
        if (html.isBlank()) {
            return listOf(
                Video(embedUrl, "診断: 空応答 status=" + response.code, embedUrl, embedHeaders),
                Video(embedUrl + "#diag2", "診断2: " + embedUrl, embedUrl + "#diag2", embedHeaders),
                Video(embedUrl + "#diag3", "診断3: 閉じるには戻る", embedUrl + "#diag3", embedHeaders),
            )
        }
        val diag = "診断: status=" + response.code + " len=" + html.length +
            " pass_md5=" + html.contains("pass_md5/") +
            " blocked=" + html.contains("blocked", ignoreCase = true) +
            " challenge=" + (html.contains("ddos-guard", ignoreCase = true) ||
                html.contains("Just a moment", ignoreCase = true))

        // DoodStream-family players (SERVER DD / my3cloud) hide the
        // stream behind a pass_md5 handshake instead of a plain URL.
        if (html.contains("pass_md5/")) {
            val dood = runCatching { resolveDood(embedUrl, html, label) }
                .getOrElse { emptyList() }
            if (dood.isNotEmpty()) return dood
        }

        val texts = mutableListOf(html)
        if (html.contains("eval(function(p,a,c,k,e")) {
            runCatching { unpackPacked(html) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.let { texts += it }
            runCatching { Unpacker.unpack(html) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.let { texts += it }
        }

        val videoHeaders = headers.newBuilder()
            .set("Referer", embedUrl)
            .build()

        val videos = mutableListOf<Video>()
        val seen = mutableSetOf<String>()
        for (text in texts) {
            for (match in STREAM_URL_REGEX.findAll(text)) {
                val url = match.value.replace("\\/", "/")
                if (!seen.add(url)) continue
                val base = label ?: host
                // Expand master HLS playlists into per-quality variant
                // entries (a media playlist is also what the app's
                // downloader can save directly).
                if (url.contains(".m3u8")) {
                    val variants = runCatching { expandMasterPlaylist(url, base, videoHeaders) }
                        .getOrElse { emptyList() }
                    for (variant in variants) {
                        val variantUrl = variant.videoUrl ?: continue
                        if (seen.add(variantUrl)) videos += variant
                    }
                }
                val resolution = RESOLUTION_REGEX.find(url)?.groupValues?.get(1)
                val quality = if (resolution != null) "$base ${resolution}p" else base
                videos += Video(url, quality, url, videoHeaders)
            }
        }
        if (videos.isEmpty()) {
            // Several entries so the quality picker stays open instead
            // of auto-playing (and instantly closing) a single item.
            videos += Video(embedUrl, diag, embedUrl, embedHeaders)
            videos += Video(embedUrl + "#diag2", "診断2: " + embedUrl, embedUrl + "#diag2", embedHeaders)
            videos += Video(embedUrl + "#diag3", "診断3: 閉じるには戻る", embedUrl + "#diag3", embedHeaders)
        }
        return videos
    }

    /**
     * DoodStream handshake: the embed page links
     * `pass_md5/<hash>/<id>?token=<token>`; fetching it returns the
     * stream base URL, and the playable URL is that base plus a random
     * suffix and the token/expiry query.
     */
    private fun resolveDood(embedUrl: String, html: String, label: String?): List<Video> {
        val diagHeaders = headers.newBuilder().set("Referer", embedUrl).build()
        fun diag(msg: String): List<Video> = listOf(
            Video(embedUrl, "診断D: " + msg, embedUrl, diagHeaders),
            Video(embedUrl + "#diag2", "診断2: dood", embedUrl + "#diag2", diagHeaders),
            Video(embedUrl + "#diag3", "診断3: 閉じるには戻る", embedUrl + "#diag3", diagHeaders),
        )
        val match = PASS_MD5_REGEX.find(html)?.value
            ?: return diag("pass_md5 matchなし")
        // Classic form carries ?token=...; newer form ends the path
        // with the token segment instead.
        val token = TOKEN_REGEX.find(match)?.groupValues?.get(1)
            ?: match.substringAfterLast('/').substringBefore('?')
                .takeIf { it.isNotBlank() }
            ?: return diag("tokenなし len=" + match.length + " tail=" + match.takeLast(70))
        val host = embedUrl.toHttpUrl().host
        val passHeaders = headers.newBuilder()
            .set("Referer", embedUrl)
            .build()
        val response = client.newCall(GET("https://$host/$match", passHeaders)).execute()
        val base = response.body.string().trim()
        if (!base.startsWith("http")) {
            return diag(
                "pass status=" + response.code + " len=" + base.length +
                    " head=" + base.take(60).replace("\n", " "),
            )
        }
        val random = (1..10).map { RANDOM_CHARS[Random.nextInt(RANDOM_CHARS.length)] }
            .joinToString("")
        val url = base + random + "?token=" + token + "&expiry=" + System.currentTimeMillis()
        val videoHeaders = headers.newBuilder()
            .set("Referer", embedUrl)
            .build()
        return listOf(Video(url, label ?: host, url, videoHeaders))
    }

    /** Fetches an HLS master playlist and returns its variants as videos. */
    private fun expandMasterPlaylist(url: String, baseLabel: String, videoHeaders: Headers): List<Video> {
        val response = client.newCall(GET(url, videoHeaders)).execute()
        val body = response.body.string()
        if (!body.contains("#EXT-X-STREAM-INF")) return emptyList()
        val playlistUrl = url.toHttpUrl()
        val variants = mutableListOf<Pair<Int, Video>>()
        var pendingHeight: Int? = null
        for (line in body.lines()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                pendingHeight = Regex("""RESOLUTION=\d+x(\d+)""").find(trimmed)
                    ?.groupValues?.get(1)?.toIntOrNull()
            } else if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                val variantUrl = playlistUrl.resolve(trimmed)?.toString() ?: continue
                val height = pendingHeight
                val quality = if (height != null) "$baseLabel ${height}p" else baseLabel
                variants += (height ?: 0) to Video(variantUrl, quality, variantUrl, videoHeaders)
                pendingHeight = null
            }
        }
        return variants.sortedByDescending { it.first }.map { it.second }
    }

    /**
     * Unpacks Dean Edwards packer scripts whose argument list ends with
     * `.split('|')))` (no trailing `,0,{}`) and whose radix is not 62 —
     * the variant used by lulustream-clone players (lplaygo / playmogo).
     * The shared [Unpacker] only handles the classic `,0,{}` ending.
     */
    private fun unpackPacked(script: String): String {
        val marker = script.indexOf("eval(function(p,a,c,k,e")
        if (marker < 0) return ""
        val start = script.indexOf("}('", marker)
        if (start < 0) return ""
        val splitIdx = script.indexOf(".split('|')", start)
        if (splitIdx < 0) return ""
        val block = script.substring(start + 3, splitIdx).replace("\\'", "\"")
        val payloadEnd = block.indexOf("',")
        if (payloadEnd < 0) return ""
        val payload = block.substring(0, payloadEnd)
        val radix = block.substring(payloadEnd + 2)
            .substringBefore(',')
            .trim()
            .toIntOrNull() ?: 62
        val dictStart = block.indexOf('\'', payloadEnd + 2)
        if (dictStart < 0) return ""
        val dictionary = block.substring(dictStart + 1).split("|")
        return WORD_REGEX.replace(payload) { match ->
            val key = match.value
            var index = 0
            for (ch in key) {
                index = index * radix + digitValue(ch)
            }
            if (index >= dictionary.size) {
                key
            } else {
                dictionary[index].ifEmpty { key }
            }
        }
    }

    private fun digitValue(ch: Char): Int = when {
        ch.code <= '9'.code -> ch.code - '0'.code
        ch.code >= 'a'.code -> ch.code - ('a'.code - 10)
        else -> ch.code - ('A'.code - 36)
    }

    companion object {
        // WordPress categories from the site menu (verified 2026-11-29).
        private val CATEGORIES = listOf(
            "指定なし" to "",
            "Amateur" to "amateur",
            "Asian" to "asian",
            "Collection" to "collection",
            "Cosplay" to "cosplay",
            "FC2" to "fc2",
            "JAV" to "jav",
            "Massage" to "massage",
            "OnlyFans" to "onlyfan",
            "Uncensored" to "uncensored",
            "Upskirt" to "upskirt",
            "Voyeur" to "voyeur",
            "Western" to "western",
            "Uncategorized" to "uncategorized",
        )

        private const val EPISODE_MARKER = "jm_ep"
        private const val SERVER_MARKER = "jm_sv"
        private val TITLE_LINE_REGEX = Regex("""^Title\s+(\d+)\s*:\s*(.+)$""")
        private val EMBED_PATH_REGEX = Regex("""https?://[^/]+/e/[A-Za-z0-9]+""")
        private val STREAM_URL_REGEX = Regex("""https?://[^"'\s\\]+\.(?:m3u8|mp4)(?:\?[^"'\s\\]*)?""")
        private val RESOLUTION_REGEX = Regex("""(\d{3,4})p""")
        private val WORD_REGEX = Regex("""\w+""")
        private val PASS_MD5_REGEX = Regex("""pass_md5/[^"'\s]+""")
        private val TOKEN_REGEX = Regex("""[?&]token=([A-Za-z0-9]+)""")
        private const val RANDOM_CHARS =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    }
}
