package eu.kanade.tachiyomi.animeextension.all.dailymotion

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject

/**
 * Dailymotion (www.dailymotion.com).
 *
 * Listings, search and details come from the keyless public API
 * (api.dailymotion.com). Playback comes from the player metadata
 * endpoint (www.dailymotion.com/player/metadata/video/<id>): its
 * "qualities" map carries an adaptive HLS master under "auto"
 * (what the site's own player plays) and, on some videos, direct
 * MP4 renditions under numeric keys. The manifest URL is signed
 * and refused the build sandbox's egress (403), but plays from a
 * normal residential connection — verified in a real browser on
 * the user's device before this source was written.
 */
class Dailymotion : AnimeHttpSource() {

    override val name = "Dailymotion"

    override val baseUrl = "https://www.dailymotion.com"

    override val lang = "all"

    override val supportsLatest = true

    private val apiBase = "https://api.dailymotion.com"

    // Dailymotion's streaming endpoints refuse the app's ancient
    // default user agent with a 403 (the same failure Pimpbunny
    // hit behind DDoS-Guard): present a current desktop Chrome
    // identity on every request, playback included.
    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set(
            "User-Agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/131.0.0.0 Safari/537.36",
        )
        .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .set("Accept-Language", "ja,en-US;q=0.7,en;q=0.3")

    // ============================== Listings ==============================

    private fun videosRequest(page: Int, sort: String, channel: String?, search: String?): Request {
        val builder = "$apiBase/videos".toHttpUrl().newBuilder()
            .addQueryParameter("fields", "id,title,thumbnail_720_url,owner.screenname")
            .addQueryParameter("limit", "30")
            .addQueryParameter("page", page.toString())
        if (search != null) {
            builder.addQueryParameter("search", search)
        } else {
            builder.addQueryParameter("sort", sort)
        }
        if (!channel.isNullOrEmpty()) {
            builder.addQueryParameter("channel", channel)
        }
        return GET(builder.build().toString(), headers)
    }

    private fun parseVideoList(response: Response): AnimesPage {
        val root = JSONObject(response.body.string())
        val list = root.optJSONArray("list") ?: return AnimesPage(emptyList(), false)
        val items = (0 until list.length()).mapNotNull { i ->
            val item = list.optJSONObject(i) ?: return@mapNotNull null
            val id = item.optString("id")
            if (id.isEmpty()) return@mapNotNull null
            SAnime.create().apply {
                title = item.optString("title")
                url = "$baseUrl/video/$id"
                thumbnail_url = item.optString("thumbnail_720_url").ifEmpty { null }
                // The API returns flattened dotted keys, not a
                // nested owner object.
                author = item.optString("owner.screenname").ifEmpty { null }
            }
        }
        return AnimesPage(items, root.optBoolean("has_more"))
    }

    override fun popularAnimeRequest(page: Int): Request =
        videosRequest(page, "trending", null, null)

    override fun popularAnimeParse(response: Response): AnimesPage = parseVideoList(response)

    override fun latestUpdatesRequest(page: Int): Request =
        videosRequest(page, "recent", null, null)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseVideoList(response)

    // ============================== Search ==============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val channel = filters.filterIsInstance<ChannelFilter>().firstOrNull()?.slug()
        val sort = filters.filterIsInstance<SortFilter>().firstOrNull()?.slug() ?: "recent"
        return if (query.isNotBlank()) {
            videosRequest(page, sort, channel, query)
        } else {
            videosRequest(page, sort, channel, null)
        }
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseVideoList(response)

    // ============================== Details ==============================

    override fun animeDetailsRequest(anime: SAnime): Request {
        val id = anime.url.substringAfterLast("/")
        val fields = "title,description,thumbnail_720_url,owner.screenname,channel,tags"
        return GET("$apiBase/video/$id?fields=$fields", headers)
    }

    override fun animeDetailsParse(response: Response): SAnime {
        val item = JSONObject(response.body.string())
        return SAnime.create().apply {
            title = item.optString("title")
            thumbnail_url = item.optString("thumbnail_720_url").ifEmpty { null }
            author = item.optString("owner.screenname").ifEmpty { null }
            val genres = mutableListOf<String>()
            item.optString("channel").takeIf { it.isNotEmpty() }?.let { genres.add(it) }
            item.optJSONArray("tags")?.let { tags ->
                for (i in 0 until tags.length()) {
                    tags.optString(i).takeIf { it.isNotEmpty() }?.let { genres.add(it) }
                }
            }
            genre = genres.distinct().joinToString(", ").ifEmpty { null }
            description = item.optString("description").ifEmpty { null }
            status = SAnime.COMPLETED
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListRequest(anime: SAnime): Request = GET(anime.url, headers)

    override fun episodeListParse(response: Response): List<SEpisode> {
        val pageUrl = response.request.url.toString()
        return listOf(
            SEpisode.create().apply {
                url = pageUrl
                name = "Video"
                episode_number = 1f
            },
        )
    }

    // ============================== Playback ==============================

    override fun videoListRequest(episode: SEpisode): Request {
        val id = episode.url.substringAfterLast("/")
        // The metadata endpoint is a player-internal call: send
        // the video page as Referer, like the site's player does.
        val requestHeaders = headers.newBuilder()
            .set("Referer", "$baseUrl/video/$id")
            .build()
        return GET("https://www.dailymotion.com/player/metadata/video/$id", requestHeaders)
    }

    override fun videoListParse(response: Response): List<Video> {
        val root = JSONObject(response.body.string())
        val qualities = root.optJSONObject("qualities") ?: return emptyList()
        val pageUrl = "$baseUrl/video/" + response.request.url.toString().substringAfterLast("/")
        val playbackHeaders = playbackHeaders(response, pageUrl)

        // DMDBG3: TEMP diagnostic — master and variant answer
        // 200 through this client even bare; the segment lines in
        // the variant are relative, so resolve the first one
        // against the variant URL and probe it, and show its form.
        run {
            val autoUrl = qualities.optJSONArray("auto")?.optJSONObject(0)?.optString("url").orEmpty()
            fun fetch(url: String, headers: Headers?): Pair<Int, String> = runCatching {
                val builder = Request.Builder().url(url).get()
                if (headers != null) builder.headers(headers)
                client.newCall(builder.build()).execute().use { resp ->
                    resp.code to resp.body.string()
                }
            }.getOrDefault(-1 to "")

            val (masterCode, masterBody) = fetch(autoUrl, playbackHeaders)
            val variantUrl = masterBody.lineSequence()
                .firstOrNull { it.startsWith("http") }
                ?.trim().orEmpty()
            val (variantCode, variantBody) = if (variantUrl.isNotEmpty()) {
                fetch(variantUrl, playbackHeaders)
            } else {
                -9 to ""
            }
            val (variantBare, _) = if (variantUrl.isNotEmpty()) {
                fetch(variantUrl, null)
            } else {
                -9 to ""
            }
            val segmentRef = variantBody.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                .orEmpty()
            val segmentUrl = if (segmentRef.isNotEmpty() && variantUrl.isNotEmpty()) {
                variantUrl.toHttpUrl().resolve(segmentRef)?.toString().orEmpty()
            } else {
                ""
            }
            val (segFull, _) = if (segmentUrl.isNotEmpty()) {
                fetch(segmentUrl, playbackHeaders)
            } else {
                -9 to ""
            }
            val (segBare, _) = if (segmentUrl.isNotEmpty()) {
                fetch(segmentUrl, null)
            } else {
                -9 to ""
            }
            fun hostOf(u: String): String = runCatching {
                u.substringAfter("://").substringBefore("/")
            }.getOrDefault("?")
            throw RuntimeException(
                "DMDBG3 master=$masterCode variant=$variantCode/$variantBare " +
                    "seg=$segFull/$segBare@${hostOf(segmentUrl)} ref=${segmentRef.take(50)}",
            )
        }

        val videos = mutableListOf<Video>()
        // The adaptive HLS master first: it is what the site's own
        // player plays by default.
        qualities.optJSONArray("auto")?.optJSONObject(0)?.optString("url")
            ?.takeIf { it.isNotEmpty() }
            ?.let { videos.add(Video(it, "Auto", it, playbackHeaders)) }
        // Direct MP4 renditions, best first, when the video has any.
        val names = qualities.names()
        if (names != null) {
            val numericKeys = (0 until names.length())
                .map { names.getString(it) }
                .filter { it != "auto" }
                .sortedByDescending { it.toIntOrNull() ?: 0 }
            for (key in numericKeys) {
                val renditions = qualities.optJSONArray(key) ?: continue
                for (i in 0 until renditions.length()) {
                    val url = renditions.optJSONObject(i)?.optString("url").orEmpty()
                    if (url.isNotEmpty()) {
                        videos.add(Video(url, "${key}p", url, playbackHeaders))
                    }
                }
            }
        }
        return videos
    }

    private fun playbackHeaders(response: Response, pageUrl: String): Headers {
        val builder = headers.newBuilder().set("Referer", pageUrl)
        val cookies = client.cookieJar.loadForRequest(response.request.url)
        if (cookies.isNotEmpty()) {
            builder.set("Cookie", cookies.joinToString("; ") { "${it.name}=${it.value}" })
        }
        return builder.build()
    }

    // ============================== Filters ==============================

    private class ChannelFilter :
        AnimeFilter.Select<String>("チャンネル", CHANNELS.map { it.first }.toTypedArray()) {
        fun slug(): String? = CHANNELS[state].second

        companion object {
            private val CHANNELS: List<Pair<String, String?>> = listOf(
                "すべて" to null,
                "Animals" to "animals",
                "Cars" to "auto",
                "Celeb" to "people",
                "Comedy & Entertainment" to "fun",
                "Creative" to "creation",
                "Education" to "school",
                "Gaming" to "videogames",
                "Kids" to "kids",
                "Lifestyle & How-to" to "lifestyle",
                "Movies" to "shortfilms",
                "Music" to "music",
                "News" to "news",
                "Sports" to "sport",
                "Tech" to "tech",
                "Travel" to "travel",
                "TV" to "tv",
                "Webcam" to "webcam",
            )
        }
    }

    private class SortFilter :
        AnimeFilter.Select<String>("並び替え", SORTS.map { it.first }.toTypedArray()) {
        fun slug(): String = SORTS[state].second

        companion object {
            private val SORTS: List<Pair<String, String>> = listOf(
                "新着" to "recent",
                "トレンド" to "trending",
                "人気・全期間" to "visited",
                "人気・今週" to "visited-week",
                "人気・今月" to "visited-month",
            )
        }
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        ChannelFilter(),
        SortFilter(),
    )
}
