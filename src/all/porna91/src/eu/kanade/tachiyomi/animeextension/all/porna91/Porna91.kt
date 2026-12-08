package eu.kanade.tachiyomi.animeextension.all.porna91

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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.net.URLEncoder
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/**
 * 91Porna (91porna.com) — covers the site's main /comic video
 * section only (the avdetail Japanese-AV section, moviesets,
 * melonshort, novels and articles are separate subsystems).
 *
 * Listings: /comic/index/video?category=<slug>&page=<n> (23 cards);
 * search: /comic/index/search?keyword=<q>&page=<n>. Cards are
 * div.video-item with a poster img[data-src] and an h2 title.
 * Details come from the page's JSON-LD VideoObject (name,
 * description, keywords, author, thumbnailUrl).
 * Playback: POST /api/videos/<video_key>/playback with {} returns
 * signed AES-128 HLS streams plus a cdn block; the site's player
 * sends the cdn authValue as an "x-cdn-auth" header on playlist
 * requests, so it is passed along with the Video.
 */
class Porna91 : AnimeHttpSource() {

    override val name = "91Porna"

    override val baseUrl = "https://91porna.com"

    override val lang = "all"

    override val supportsLatest = true

    // ============================== Popular / Latest ==============================

    override fun popularAnimeRequest(page: Int): Request =
        GET("$baseUrl/comic/index/video?category=now_hot&page=$page", headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseListing(response)

    override fun latestUpdatesRequest(page: Int): Request =
        GET("$baseUrl/comic/index/video?category=new_update&page=$page", headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseListing(response)

    private fun parseListing(response: Response): AnimesPage {
        val document = response.asJsoup()
        val currentPage = response.request.url.queryParameter("page")?.toIntOrNull() ?: 1
        val items = document.select("div.video-item").mapNotNull { card ->
            val link = card.selectFirst("a[href*=detail?video_key=]") ?: return@mapNotNull null
            val href = link.attr("href")
            val img = card.selectFirst("img[data-src]")
            val title = card.selectFirst("h2")?.text()?.trim()
                ?: img?.attr("alt")?.trim()
                ?: return@mapNotNull null
            SAnime.create().apply {
                this.title = title
                setUrlWithoutDomain(href)
                thumbnail_url = thumbUrl(img?.attr("data-src")?.takeIf { it.isNotEmpty() })
            }
        }
        var maxPage = currentPage
        for (a in document.select("a[href*=page=]")) {
            val m = PAGE_REGEX.find(a.attr("href")) ?: continue
            val p = m.groupValues[1].toIntOrNull() ?: continue
            if (p > maxPage) maxPage = p
        }
        return AnimesPage(items, maxPage > currentPage)
    }

    // ============================== Search ==============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        if (query.isNotBlank()) {
            val q = URLEncoder.encode(query, "UTF-8")
            return GET("$baseUrl/comic/index/search?keyword=$q&page=$page", headers)
        }
        val category = filters.filterIsInstance<CategoryFilter>().firstOrNull()?.slug() ?: "new_update"
        return GET("$baseUrl/comic/index/video?category=$category&page=$page", headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseListing(response)

    // ============================== Details ==============================

    override fun animeDetailsParse(response: Response): SAnime {
        val document = response.asJsoup()
        val anime = SAnime.create()
        var videoObject: JSONObject? = null
        for (script in document.select("script[type=application/ld+json]")) {
            val found = try {
                findVideoObject(JSONObject(script.data()))
            } catch (e: Exception) {
                null
            }
            if (found != null) {
                videoObject = found
                break
            }
        }
        val vo = videoObject
        if (vo != null) {
            anime.title = vo.optString("name")
            anime.description = vo.optString("description")
            anime.author = vo.optJSONObject("author")?.optString("name")?.takeIf { it.isNotEmpty() }
            val keywords = vo.optJSONArray("keywords")
            anime.genre = when {
                keywords != null && keywords.length() > 0 ->
                    (0 until keywords.length()).map { keywords.optString(it) }
                        .filter { it.isNotEmpty() }.joinToString(", ")
                else -> vo.optString("genre").takeIf { it.isNotEmpty() }
            }
            val thumbs = vo.optJSONArray("thumbnailUrl")
            if (thumbs != null && thumbs.length() > 0) {
                anime.thumbnail_url = verifiedThumbUrl(thumbs.optString(0))
            }
        }
        if (anime.title.isEmpty()) {
            anime.title = document.selectFirst("meta[property=og:title]")?.attr("content")
                ?.substringBefore(" - ")?.trim().orEmpty()
        }
        if (anime.thumbnail_url.isNullOrEmpty()) {
            anime.thumbnail_url = verifiedThumbUrl(
                document.selectFirst("meta[property=og:image]")?.attr("content"),
            )
        }
        anime.status = SAnime.COMPLETED
        return anime
    }

    private fun findVideoObject(node: Any?): JSONObject? {
        when (node) {
            is JSONObject -> {
                if (node.optString("@type") == "VideoObject") return node
                val keys = node.keys()
                while (keys.hasNext()) {
                    findVideoObject(node.opt(keys.next()))?.let { return it }
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    findVideoObject(node.opt(i))?.let { return it }
                }
            }
        }
        return null
    }

    // ============================== Episodes ==============================

    override fun episodeListParse(response: Response): List<SEpisode> {
        return listOf(
            SEpisode.create().apply {
                name = "Video"
                episode_number = 1f
                val reqUrl = response.request.url
                val path = reqUrl.encodedPath +
                    (reqUrl.encodedQuery?.let { "?$it" } ?: "")
                setUrlWithoutDomain(path)
            },
        )
    }

    // ============================== Videos ==============================

    override fun videoListRequest(episode: SEpisode): Request {
        val id = VIDEO_KEY_REGEX.find(episode.url)?.groupValues?.get(1)
            ?: throw Exception("video_key が取得できませんでした")
        val detailUrl = "$baseUrl/comic/index/detail?video_key=$id"
        return Request.Builder()
            .url("$baseUrl/api/videos/$id/playback")
            .headers(headers)
            .header("Referer", detailUrl)
            .post("{}".toRequestBody(JSON_MEDIA_TYPE))
            .build()
    }

    override fun videoListParse(response: Response): List<Video> {
        val root = JSONObject(response.body.string())
        if (root.optInt("status") != 1) {
            throw Exception(root.optString("msg", "再生情報を取得できませんでした"))
        }
        val data = root.optJSONObject("data") ?: throw Exception("再生情報が空でした")
        val streams = data.optJSONObject("streams") ?: throw Exception("ストリームがありません")
        val cdn = data.optJSONObject("cdn")
        val videoHeaders = Headers.Builder().apply {
            val authValue = cdn?.optString("authValue").orEmpty()
            val authKey = cdn?.optString("authKey")?.takeIf { it.isNotEmpty() } ?: "x-cdn-auth"
            if (authValue.isNotEmpty()) set(authKey, authValue)
            set("Referer", "$baseUrl/")
        }.build()
        val videos = mutableListOf<Video>()
        val main = streams.optString("main")
        if (main.isNotEmpty()) videos += Video(main, "HD", main, videoHeaders)
        val hevc = streams.optString("hevc")
        if (hevc.isNotEmpty()) videos += Video(hevc, "HEVC", hevc, videoHeaders)
        if (videos.isEmpty()) throw Exception("再生URLがありません")
        return videos
    }

    // ============================== Thumbnails ==============================

    /**
     * The site's poster CDN serves AES-128-CBC-encrypted bytes (the
     * web player decrypts them in crypto_image.js with a hardcoded
     * key/iv), so image loaders cannot render the raw URLs. Route
     * thumbnails through a tiny loopback server that fetches,
     * decrypts when needed, and serves plain image bytes — the same
     * pattern as AIVFree's LoadVid playlist server. Plain images
     * (magic bytes intact) pass through untouched.
     */
    private fun thumbUrl(raw: String?): String? {
        if (raw.isNullOrEmpty()) return null
        ImageDecryptServer.ensureStarted()
        return ImageDecryptServer.urlFor(raw)
    }

    /**
     * Details thumbnails come from a different CDN
     * (expose.eisees.com) whose responses can be empty; setting one
     * blindly would replace the working listing poster with a blank.
     * Only adopt a details thumbnail after fetching it once and
     * confirming it decodes to a real image; otherwise leave the
     * field unset so the listing poster survives.
     */
    private fun verifiedThumbUrl(raw: String?): String? {
        if (raw.isNullOrEmpty()) return null
        ImageDecryptServer.ensureStarted()
        val bytes = ImageDecryptServer.fetchRaw(raw) ?: return null
        if (ImageDecryptServer.decodeImage(bytes) == null) return null
        return thumbUrl(raw)
    }

    object ImageDecryptServer {
        private val keySpec = SecretKeySpec("f5d965df75336270".toByteArray(Charsets.UTF_8), "AES")
        private val ivSpec = IvParameterSpec("97b60394abc2fbe1".toByteArray(Charsets.UTF_8))

        @Volatile
        private var port: Int = 0

        // A dedicated client: sharing the app's client put poster
        // fetches in the same per-host dispatcher queue as the app's
        // own calls, which starved some posters into timeouts
        // (intermittent blanks while scrolling).
        private val imageClient: okhttp3.OkHttpClient by lazy {
            val dispatcher = okhttp3.Dispatcher().apply {
                maxRequests = 32
                maxRequestsPerHost = 16
            }
            okhttp3.OkHttpClient.Builder()
                .dispatcher(dispatcher)
                .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .build()
        }

        private val cache = object : LinkedHashMap<String, ByteArray>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>): Boolean =
                size > 48
        }

        fun ensureStarted() {
            if (port != 0) return
            synchronized(this) {
                if (port != 0) return
                val socket = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
                port = socket.localPort
                thread(isDaemon = true, name = "porna91-img") {
                    while (!socket.isClosed) {
                        val conn = try {
                            socket.accept()
                        } catch (e: Exception) {
                            break
                        }
                        thread(isDaemon = true) { handle(conn) }
                    }
                }
            }
        }

        fun urlFor(raw: String): String =
            "http://127.0.0.1:$port/i?u=${URLEncoder.encode(raw, "UTF-8")}"

        /** Fetch raw bytes with one retry; null on failure. */
        fun fetchRaw(url: String): ByteArray? {
            repeat(2) {
                try {
                    val req = Request.Builder()
                        .url(url)
                        .header(
                            "User-Agent",
                            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                                "AppleWebKit/537.36 (KHTML, like Gecko) " +
                                "Chrome/131.0.0.0 Safari/537.36",
                        )
                        .header("Referer", "https://91porna.com/")
                        .build()
                    imageClient.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val body = resp.body.bytes()
                            if (body.isNotEmpty()) return body
                        }
                    }
                } catch (e: Exception) {
                    // fall through to the retry
                }
            }
            return null
        }

        private fun handle(conn: java.net.Socket) {
            conn.use { s ->
                try {
                    s.soTimeout = 15000
                    val reader = s.getInputStream().bufferedReader()
                    val requestLine = reader.readLine() ?: return
                    while (true) {
                        val line = reader.readLine()
                        if (line.isNullOrEmpty()) break
                    }
                    val target = requestLine.split(' ').getOrNull(1) ?: return
                    val query = target.substringAfter('?', "")
                    val encoded = query.split('&')
                        .firstOrNull { it.startsWith("u=") }?.substring(2)
                        ?: return
                    val rawUrl = URLDecoder.decode(encoded, "UTF-8")
                    val bytes = synchronized(cache) { cache[rawUrl] }
                        ?: fetchRaw(rawUrl)?.let { fetched ->
                            decodeImage(fetched)?.also { plain ->
                                synchronized(cache) { cache[rawUrl] = plain }
                            }
                        }
                    val out = s.getOutputStream()
                    if (bytes == null) {
                        out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    } else {
                        val type = when {
                            bytes.size >= 4 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() -> "image/png"
                            bytes.size >= 12 && bytes[8] == 0x57.toByte() && bytes[9] == 0x45.toByte() -> "image/webp"
                            bytes.size >= 6 && bytes[0] == 0x47.toByte() && bytes[1] == 0x49.toByte() -> "image/gif"
                            else -> "image/jpeg"
                        }
                        out.write(
                            "HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray(),
                        )
                        out.write(bytes)
                    }
                    out.flush()
                } catch (e: Exception) {
                    // A failed thumbnail must not take the server down.
                }
            }
        }

        private fun hasImageMagic(bytes: ByteArray): Boolean {
            if (bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()) return true
            if (bytes.size >= 4 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()) return true
            if (bytes.size >= 6 && bytes[0] == 0x47.toByte() && bytes[1] == 0x49.toByte() && bytes[2] == 0x46.toByte()) return true
            if (bytes.size >= 12 && bytes[0] == 0x52.toByte() && bytes[1] == 0x49.toByte() && bytes[8] == 0x57.toByte() && bytes[9] == 0x45.toByte()) return true
            return false
        }

        /**
         * Returns displayable image bytes, or null when the payload
         * is empty or cannot be turned into an image (so callers can
         * fail instead of serving a blank).
         */
        fun decodeImage(bytes: ByteArray): ByteArray? {
            if (bytes.isEmpty()) return null
            if (hasImageMagic(bytes)) return bytes
            val plain = try {
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(Cipher.DECRYPT_MODE, keySpec, ivSpec)
                cipher.doFinal(bytes)
            } catch (e: Exception) {
                return null
            }
            return if (hasImageMagic(plain)) plain else null
        }
    }

    // ============================== Filters ==============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(CategoryFilter())

    class CategoryFilter : AnimeFilter.Select<String>("カテゴリ", DISPLAY_NAMES) {
        fun slug(): String = SLUGS[state.coerceIn(0, SLUGS.lastIndex)]
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val PAGE_REGEX = Regex("""[?&]page=(\d+)""")
        private val VIDEO_KEY_REGEX = Regex("""video_key=(\d+)""")

        private val DISPLAY_NAMES = arrayOf(
            "最近更新",
            "当前热门",
            "本月热门",
            "播放最多",
            "原创",
            "高清",
            "收藏最多",
            "评论最多",
            "10分钟以上",
            "20分钟以上",
        )

        private val SLUGS = arrayOf(
            "new_update",
            "now_hot",
            "month_hot",
            "play",
            "original",
            "hd",
            "max_collect",
            "now_month_comment",
            "ten_minutes",
            "twenty_minutes",
        )
    }
}
