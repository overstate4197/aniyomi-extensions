package eu.kanade.tachiyomi.animeextension.all.aivfree

import android.util.Base64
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
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import org.jsoup.nodes.Document

/**
 * AIVFree (aivfree.com) — idol video (IV) streaming index.
 *
 * The site is a DataLife Engine blog: listings are `div.thumb` cards,
 * and each post page carries its streaming mirrors as hidden
 * `textarea.aiv-host-source` elements (lplaygo, firestream, peestream,
 * loadvid, ...). Each mirror becomes one episode; lplaygo (a lulustream
 * clone) is the reliably extractable host, the others are attempted
 * generically and fall back to the lplaygo mirror when they yield
 * nothing. Some posts carry no host textareas at all; their only embed
 * is an iframe inside the description text (`.aiv-full-story`), which
 * postEmbeds falls back to.
 */
class Aivfree : AnimeHttpSource() {

    override val name = "AIVFree"

    override val baseUrl = "https://aivfree.com"

    override val lang = "all"

    override val supportsLatest = true

    // ============================== Listing ==============================

    override fun popularAnimeRequest(page: Int): Request {
        // Most-viewed: the site's own sort UI (the dle_change_sort
        // form) POSTs these fields to the listing URL and the POST
        // response IS the sorted listing — there is no GET form
        // (/sort/ URLs 404, query params are ignored, no cookie
        // persistence). Verified 2026-11-30: page 1 is fully
        // disjoint from the latest list, page 2 is the same POST
        // to /page/2/.
        val body = FormBody.Builder()
            .add("dlenewssortby", "news_read")
            .add("dledirection", "desc")
            .add("set_new_sort", "dle_sort_main")
            .add("set_direction_sort", "dle_direction_main")
            .build()
        return POST(listingUrl(page), headers, body)
    }

    override fun popularAnimeParse(response: Response): AnimesPage = parseListing(response)

    override fun latestUpdatesRequest(page: Int): Request = GET(listingUrl(page), headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseListing(response)

    private fun listingUrl(page: Int): String =
        if (page <= 1) baseUrl else "$baseUrl/page/$page/"

    private fun parseListing(response: Response): AnimesPage {
        val document = response.asJsoup()
        val anime = document.select("div.thumb").mapNotNull { element ->
            val link = element.selectFirst("a.th-title") ?: element.selectFirst("a.th-img")
                ?: return@mapNotNull null
            SAnime.create().apply {
                setUrlWithoutDomain(link.attr("abs:href"))
                title = link.text().trim()
                thumbnail_url = element.selectFirst("a.th-img img")?.attr("abs:src")
            }
        }
        val currentPage = PAGE_PATH_REGEX.find(response.request.url.encodedPath)
            ?.groupValues?.get(1)?.toIntOrNull() ?: 1
        val hasNext = document.select("a[href]").any {
            it.attr("href").contains("/page/${currentPage + 1}/")
        }
        return AnimesPage(anime, hasNext)
    }

    // ============================== Search ==============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        if (query.isNotBlank()) {
            // A typed query always runs the real search. Letting a
            // selected category silently replace it with a section
            // browse made the results look unrelated (the query was
            // ignored entirely). DLE's combined category search
            // needs numeric category IDs the site never exposes,
            // so the query wins; the category applies to browsing.
            val url = "$baseUrl/index.php".toHttpUrl().newBuilder()
                .addQueryParameter("do", "search")
                .addQueryParameter("subaction", "search")
                .addQueryParameter("story", query)
                .build()
            return GET(url.toString(), headers)
        }
        // No query: a selected category browses that section.
        val slug = filters.filterIsInstance<CategoryFilter>().firstOrNull()?.slug().orEmpty()
        if (slug.isNotEmpty()) {
            val url = if (page <= 1) "$baseUrl/$slug/" else "$baseUrl/$slug/page/$page/"
            return GET(url, headers)
        }
        return GET(listingUrl(page), headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseListing(response)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(CategoryFilter())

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
            title = document.selectFirst("h1")?.text()?.trim()
                ?: document.selectFirst("meta[property=og:title]")?.attr("content")
                    ?.substringBefore(" »")?.trim()
                ?: ""
            // NOTE: do not take a thumbnail from .f-desc — for many posts
            // it only holds a rapidgator banner gif, which then replaces
            // the (correct) listing cover on the details screen.
            description = document.selectFirst(".f-desc")?.text()?.trim()
                ?.takeIf { it.length > 3 }
                ?: document.select(".full-tags")
                    .joinToString("\n") { it.text().trim() }
                    .takeIf { it.isNotBlank() }
            genre = document.selectFirst("meta[name=news_keywords]")?.attr("content")
                ?.split(",")?.map { it.trim() }?.filter { it.isNotBlank() }
                ?.joinToString(", ")
            status = SAnime.COMPLETED
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val pagePath = response.request.url.toString().removePrefix(baseUrl)
        val hosts = postEmbeds(document)
        return hosts.mapIndexed { index, embedUrl ->
            SEpisode.create().apply {
                name = "Host ${index + 1} · ${hostLabel(embedUrl)}"
                episode_number = (index + 1).toFloat()
                url = embedUrl + PAGE_MARKER + pagePath
            }
        }
    }

    private fun hostLabel(embedUrl: String): String {
        val host = runCatching { embedUrl.toHttpUrl().host }.getOrElse { "" }
        return when {
            host.contains("lplaygo") || host.contains("playmogo") -> "LPlay"
            host.contains("luluvid") -> "LuluVido"
            host.contains("frstream") || host.contains("firestream") -> "Firestream"
            host.contains("peeplayer") || host.contains("peestream") -> "PeeStream"
            host.contains("loadvid") -> "LoadVid"
            else -> host.removePrefix("www.").substringBefore(".").ifBlank { "Server" }
        }
    }

    // ============================== Videos ==============================

    override fun videoListRequest(episode: SEpisode): Request {
        val embedUrl = episode.url.substringBefore(PAGE_MARKER)
        val pagePath = episode.url.substringAfter(PAGE_MARKER, "")
        return GET(
            embedUrl,
            headers.newBuilder()
                .set("Referer", baseUrl + pagePath)
                .set(HEADER_PAGE_PATH, pagePath)
                .build(),
        )
    }

    override fun videoListParse(response: Response): List<Video> {
        val embedUrl = response.request.url.toString()
        val pagePath = response.request.headers[HEADER_PAGE_PATH] ?: ""
        val videos = runCatching {
            extractFromEmbed(embedUrl, response.body.string())
        }.getOrElse { emptyList() }
        if (videos.isNotEmpty()) return videos
        if (pagePath.isBlank()) return videos

        // Fallback: try the post's other mirrors (same video), best first.
        val mirrors = runCatching { parentEmbeds(pagePath) }.getOrElse { emptyList() }
            .filter { it != embedUrl }
            .sortedBy { hostPreference(it) }
        for (mirror in mirrors.take(4)) {
            val found = runCatching { fetchAndExtract(mirror, pagePath) }
                .getOrElse { emptyList() }
            if (found.isNotEmpty()) return found
        }
        return videos
    }

    private fun parentEmbeds(pagePath: String): List<String> {
        val pageResponse = client.newCall(GET(baseUrl + pagePath, headers)).execute()
        val document = pageResponse.asJsoup()
        return postEmbeds(document)
    }

    private fun postEmbeds(document: Document): List<String> {
        val hosts = document.select("textarea.aiv-host-source")
            .map { it.text().trim() }
            .filter { it.startsWith("http") }
            .distinct()
        if (hosts.isNotEmpty()) return hosts
        // No host textareas: some posts embed their only player as an
        // iframe in the description text (e.g. post 31378, whose
        // toolbar is empty and whose description carries a LoadVid
        // iframe). Without this fallback such posts get no episodes.
        return document.select(".aiv-full-story iframe")
            .map { el ->
                val src = el.attr("abs:src").ifBlank { el.attr("src") }.trim()
                if (src.startsWith("//")) "https:$src" else src
            }
            .filter { it.startsWith("http") }
            .distinct()
    }

    private fun fetchAndExtract(embedUrl: String, pagePath: String): List<Video> {
        val embedHeaders = headers.newBuilder()
            .set("Referer", baseUrl + pagePath)
            .build()
        val embedResponse = client.newCall(GET(embedUrl, embedHeaders)).execute()
        // Use the final URL after redirects (firestream.to -> frstream.life):
        // the Firestream API lives on the final origin.
        return extractFromEmbed(embedResponse.request.url.toString(), embedResponse.body.string())
    }

    private fun hostPreference(embedUrl: String): Int = when {
        embedUrl.contains("lplaygo") || embedUrl.contains("luluvid") ||
            embedUrl.contains("playmogo") -> 0
        embedUrl.contains("frstream") || embedUrl.contains("firestream") -> 1
        embedUrl.contains("peestream") || embedUrl.contains("peeplayer") -> 2
        embedUrl.contains("loadvid") -> 3
        else -> 4
    }

    private fun extractFromEmbed(embedUrl: String, html: String): List<Video> {
        if (html.isBlank()) return emptyList()
        val host = runCatching { embedUrl.toHttpUrl().host }.getOrElse { "" }
        val videoHeaders = headers.newBuilder()
            .set("Referer", embedUrl)
            .build()

        // LoadVid: the play page carries an encrypted token + CSRF token;
        // POSTing them to /videos/resolve-token returns the m3u8 content.
        if (host.contains("loadvid")) {
            return runCatching { extractLoadVid(embedUrl, html, videoHeaders) }
                .getOrElse { emptyList() }
        }

        // Firestream (frstream.life): the embed page carries an IP-bound
        // token in <script id="token-blob">; POSTing it to
        // /api/videos/<id>/resolve returns signed stream URLs as JSON.
        if (host.contains("frstream") || host.contains("firestream")) {
            return runCatching { extractFirestream(embedUrl, html, videoHeaders) }
                .getOrElse { emptyList() }
        }

        // PeeStream/peeplayer: the master playlist URL is built from the
        // page's STOK token and numeric MSG_ID.
        if (host.contains("peeplayer") || host.contains("peestream")) {
            val stok = STOK_REGEX.find(html)?.groupValues?.get(1)
            val msgId = MSG_ID_REGEX.find(html)?.groupValues?.get(1)
            if (stok != null && msgId != null) {
                val master = "https://peeplayer.com/m/$msgId/master.m3u8?t=$stok"
                return masterVideos(master, "PeeStream", videoHeaders)
            }
            return emptyList()
        }

        val texts = mutableListOf(html)
        if (html.contains("eval(function(p,a,c,k,e")) {
            runCatching { unpackPacked(html) }
                .getOrNull()?.takeIf { it.isNotBlank() }?.let { texts += it }
            runCatching { Unpacker.unpack(html) }
                .getOrNull()?.takeIf { it.isNotBlank() }?.let { texts += it }
        }

        val label = hostLabel(embedUrl)
        val videos = mutableListOf<Video>()
        val seen = mutableSetOf<String>()
        for (text in texts) {
            for (match in STREAM_URL_REGEX.findAll(text)) {
                val url = match.value.replace("\\/", "/")
                if (!seen.add(url)) continue
                if (url.contains(".m3u8")) {
                    val variants = runCatching { expandMasterPlaylist(url, label, videoHeaders) }
                        .getOrElse { emptyList() }
                    for (variant in variants) {
                        val variantUrl = variant.videoUrl ?: continue
                        if (seen.add(variantUrl)) videos += variant
                    }
                }
                val resolution = RESOLUTION_REGEX.find(url)?.groupValues?.get(1)
                val quality = if (resolution != null) "$label ${resolution}p" else label
                videos += Video(url, quality, url, videoHeaders)
            }
        }
        return videos
    }

    private fun extractLoadVid(embedUrl: String, html: String, videoHeaders: Headers): List<Video> {
        val csrf = CSRF_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()
        val token = LOADVID_TOKEN_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()
        val hash = LOADVID_HASH_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()
        val body = JSONObject().put("token", token).put("hash", hash).toString()
            .toRequestBody(JSON_MEDIA_TYPE)
        val request = Request.Builder()
            .url("https://cdn.loadvid.com/videos/resolve-token")
            .post(body)
            .headers(
                headers.newBuilder()
                    .set("Referer", embedUrl)
                    .set("X-CSRF-TOKEN", csrf)
                    .set("Accept", "application/vnd.apple.mpegurl,*/*")
                    .build(),
            )
            .build()
        val text = client.newCall(request).execute().body.string()
        if (!text.contains("#EXTM3U")) return emptyList()
        if (text.contains("#EXT-X-STREAM-INF")) {
            val variants = parseMasterText(text, embedUrl, "LoadVid", videoHeaders)
            if (variants.isNotEmpty()) return variants
        }
        // Media playlist: resolve-token returns the playlist CONTENT
        // only (the site plays it through a blob URL); no playlist
        // file exists on the storage host (every conventional name
        // 404s, verified 2026-12-03) and the endpoint is POST-only
        // (GET answers 405). The playlist therefore has to be served
        // to the player by the extension itself, and it must be over
        // HTTP: data: URIs and local file:// .m3u8 files are both
        // consumed by the player as plain playlists whose first
        // entry only ever plays (~4 s, verified on-device with a
        // 3-segment test file), while an http(s) .m3u8 goes through
        // the HLS demuxer properly. A tiny loopback HTTP server in
        // this process serves the playlist at 127.0.0.1.
        // Playlist text adjustments:
        // - Segments are TS files disguised with a .png suffix and
        //   ffmpeg's HLS demuxer rejects segment URLs whose extension
        //   is not in allowed_segment_extensions, so append a dummy
        //   "?x=.ts" query to every segment URL; the storage server
        //   ignores the query (range GET 206 and an ffmpeg decode of
        //   a rewritten segment both verified 2026-12-03).
        // - Append #EXT-X-ENDLIST when missing (VOD, not live).
        val fixedText = text.lines().joinToString("\n") { line ->
            if (line.startsWith("http")) {
                line + if (line.contains("?")) "&x=.ts" else "?x=.ts"
            } else {
                line
            }
        }
        val vodText = if (fixedText.contains("#EXT-X-ENDLIST")) {
            fixedText + "\n"
        } else {
            fixedText.trimEnd() + "\n#EXT-X-ENDLIST\n"
        }
        val safeHash = hash.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val localUrl = runCatching { LoadVidPlaylistServer.serve(safeHash, vodText) }.getOrNull()
        if (localUrl != null) {
            return listOf(Video(localUrl, "LoadVid", localUrl, videoHeaders))
        }
        // Fallback: data URI (only the first segment plays on
        // current players, but better than nothing).
        val dataUri = "data:application/vnd.apple.mpegurl;base64," +
            Base64.encodeToString(vodText.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return listOf(Video(dataUri, "LoadVid", dataUri, videoHeaders))
    }

    private fun extractFirestream(embedUrl: String, html: String, videoHeaders: Headers): List<Video> {
        val blob = TOKEN_BLOB_REGEX.find(html)?.groupValues?.get(1)?.trim()
            ?.takeIf { it.isNotBlank() } ?: return emptyList()
        val embedHttpUrl = runCatching { embedUrl.toHttpUrl() }.getOrNull() ?: return emptyList()
        val videoId = embedHttpUrl.pathSegments.lastOrNull { it.isNotBlank() }
            ?: return emptyList()
        val origin = "${embedHttpUrl.scheme}://${embedHttpUrl.host}"
        val body = JSONObject().put("blob", blob).toString()
            .toRequestBody(JSON_MEDIA_TYPE)
        val request = Request.Builder()
            .url("$origin/api/videos/$videoId/resolve")
            .post(body)
            .headers(
                headers.newBuilder()
                    .set("Referer", embedUrl)
                    .build(),
            )
            .build()
        val json = runCatching {
            JSONObject(client.newCall(request).execute().body.string())
        }.getOrNull() ?: return emptyList()

        val videos = mutableListOf<Video>()
        val hlsUrl = json.optString("signedVideoUrl").takeIf { it.startsWith("http") }
        if (hlsUrl != null) {
            val variants = runCatching { expandMasterPlaylist(hlsUrl, "Firestream", videoHeaders) }
                .getOrElse { emptyList() }
            videos += variants
            if (variants.isEmpty()) {
                videos += Video(hlsUrl, "Firestream", hlsUrl, videoHeaders)
            }
        }
        val mp4Url = json.optString("signedVideoMp4Url").takeIf { it.startsWith("http") }
        if (mp4Url != null) videos += Video(mp4Url, "Firestream MP4", mp4Url, videoHeaders)
        val sdUrl = json.optString("signedVideoSdMp4Url")
            .ifBlank { json.optString("signedVideoSdUrl") }
            .takeIf { it.startsWith("http") }
        if (sdUrl != null) videos += Video(sdUrl, "Firestream SD", sdUrl, videoHeaders)
        return videos
    }

    private fun masterVideos(masterUrl: String, label: String, videoHeaders: Headers): List<Video> {
        val variants = runCatching { expandMasterPlaylist(masterUrl, label, videoHeaders) }
            .getOrElse { emptyList() }
        return variants + Video(masterUrl, label, masterUrl, videoHeaders)
    }

    /** Fetches an HLS master playlist and returns its variants as videos. */
    private fun expandMasterPlaylist(url: String, baseLabel: String, videoHeaders: Headers): List<Video> {
        val response = client.newCall(GET(url, videoHeaders)).execute()
        return parseMasterText(response.body.string(), url, baseLabel, videoHeaders)
    }

    /** Parses HLS master playlist text into per-quality variant videos. */
    private fun parseMasterText(
        body: String,
        baseUrl: String,
        baseLabel: String,
        videoHeaders: Headers,
    ): List<Video> {
        if (!body.contains("#EXT-X-STREAM-INF")) return emptyList()
        val playlistUrl = baseUrl.toHttpUrl()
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
        // DLE sections from the site menu (verified 2026-11-29).
        private val CATEGORIES = listOf(
            "指定なし" to "",
            "IV DVD" to "iv-dvd",
            "IV CLIP" to "iv-clip",
            "IV COMING SOON" to "iv-coming-soon",
            "AV CENSORED" to "jav-censored",
            "AV UNCENSORED" to "av-uncensored",
            "AV CLIP" to "av-clip",
            "AV COMING SOON" to "av-coming-soon",
        )

        private const val PAGE_MARKER = "#aiv:"
        private const val HEADER_PAGE_PATH = "X-Aiv-Page"
        private val PAGE_PATH_REGEX = Regex("""/page/(\d+)/""")
        private val STOK_REGEX = Regex("""var STOK = "([^"]+)"""")
        private val MSG_ID_REGEX = Regex("""var MSG_ID = (\d+)""")
        private val CSRF_REGEX = Regex("""name="csrf-token" content="([^"]+)"""")
        private val TOKEN_BLOB_REGEX = Regex("""<script id="token-blob"[^>]*>([^<]+)</script>""")
        private val LOADVID_TOKEN_REGEX = Regex("""videoToken:\s*'([^']+)'""")
        private val LOADVID_HASH_REGEX = Regex("""videoHash:\s*'([^']+)'""")
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val STREAM_URL_REGEX = Regex("""https?://[^"'\s\\]+\.(?:m3u8|mp4)(?:\?[^"'\s\\]*)?""")
        private val RESOLUTION_REGEX = Regex("""(\d{3,4})p""")
        private val WORD_REGEX = Regex("""\w+""")
    }
}


/**
 * Minimal loopback HTTP server that serves generated HLS playlists
 * to the player at http://127.0.0.1:<ephemeral port>/<name>.m3u8.
 * Bound to 127.0.0.1 only; lives as long as the app process.
 */
private object LoadVidPlaylistServer {
    private var serverSocket: java.net.ServerSocket? = null
    private var port: Int = 0
    private val playlists = java.util.concurrent.ConcurrentHashMap<String, String>()

    @Synchronized
    fun serve(name: String, text: String): String {
        if (playlists.size > 8) playlists.clear()
        playlists[name] = text
        val existing = serverSocket
        if (existing == null || existing.isClosed) {
            val ss = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            port = ss.localPort
            val thread = Thread {
                while (!ss.isClosed) {
                    val socket = try {
                        ss.accept()
                    } catch (e: Exception) {
                        break
                    }
                    val handler = Thread { handle(socket) }
                    handler.isDaemon = true
                    handler.start()
                }
            }
            thread.isDaemon = true
            thread.name = "loadvid-playlist-server"
            thread.start()
        }
        return "http://127.0.0.1:$port/$name.m3u8"
    }

    private fun handle(socket: java.net.Socket) {
        try {
            socket.soTimeout = 10_000
            val reader = socket.getInputStream().bufferedReader()
            val requestLine = reader.readLine() ?: ""
            while (true) {
                val line = reader.readLine()
                if (line.isNullOrEmpty()) break
            }
            val path = requestLine.split(" ").getOrNull(1) ?: "/"
            val name = path.substringBefore("?").trim('/').removeSuffix(".m3u8")
            val text = playlists[name]
            val out = socket.getOutputStream()
            if (text != null) {
                val body = text.toByteArray(Charsets.UTF_8)
                out.write(
                    ("HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/vnd.apple.mpegurl\r\n" +
                        "Content-Length: ${body.size}\r\n" +
                        "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII),
                )
                out.write(body)
            } else {
                out.write(
                    "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        .toByteArray(Charsets.US_ASCII),
                )
            }
            out.flush()
        } catch (e: Exception) {
            // Player went away mid-request; nothing to do.
        } finally {
            runCatching { socket.close() }
        }
    }
}
