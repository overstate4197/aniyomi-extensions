package eu.kanade.tachiyomi.animeextension.all.acgdb

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * ACGDB (acgdb.de) — EXPERIMENTAL. The site is not a video tube but
 * an OpenList (AList-family) file index behind Cloudflare: folders
 * hold whole video/audio files, and playback uses the signed raw_url
 * that POST /api/fs/get returns for the requesting IP. Everything
 * here talks to the OpenList JSON API:
 *   POST /api/fs/list   {path}            -> folder entries
 *   POST /api/fs/get    {path}            -> file info + raw_url
 *   POST /api/fs/search {parent,keywords} -> needs a server-side
 *                                            search index; may be
 *                                            unavailable.
 * The default user agent is kept on purpose: the site's Cloudflare
 * check is cleared through the app's WebView flow, whose clearance
 * cookie is only valid for the app's own UA.
 *
 * A playable file is one SAnime; folders are navigated through the
 * folder filter (empty-query browse). When a folder holds no
 * playable files directly, one level of subfolders is flattened in.
 * Cover art is the sibling "-poster.png" / "-fanart.jpg" file the
 * site stores next to each video; it is resolved in details only.
 */
class Acgdb : AnimeHttpSource() {

    override val name = "ACGDB"

    override val baseUrl = "https://acgdb.de"

    override val lang = "all"

    override val supportsLatest = true

    // ============================== API helpers ==============================

    private fun apiRequest(endpoint: String, body: JSONObject, page: Int): Request {
        // The app page rides in a dummy query parameter so the parse
        // side can recover it; the API ignores unknown parameters.
        return Request.Builder()
            .url("$baseUrl$endpoint?xpage=$page")
            .headers(headers)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
    }

    private fun listRequest(path: String, page: Int): Request {
        val body = JSONObject()
            .put("path", path)
            .put("password", "")
            .put("page", 1)
            .put("per_page", 0)
            .put("refresh", false)
        return apiRequest("/api/fs/list", body, page)
    }

    private fun getRequest(path: String): Request {
        val body = JSONObject()
            .put("path", path)
            .put("password", "")
        // xpath carries the file path into the parse side, whose
        // signature only receives the response.
        return Request.Builder()
            .url("$baseUrl/api/fs/get?xpath=${URLEncoder.encode(path, "UTF-8")}")
            .headers(headers)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
    }

    private fun pathOf(response: Response): String =
        response.request.url.queryParameter("xpath") ?: ""

    /** POST an API call synchronously (used for poster lookups and
     *  subfolder flattening inside a parse). Returns data or null. */
    private fun apiData(endpoint: String, body: JSONObject): JSONObject? {
        return try {
            val req = Request.Builder()
                .url("$baseUrl$endpoint")
                .headers(headers)
                .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()
            client.newCall(req).execute().use { resp ->
                val root = JSONObject(resp.body.string())
                if (root.optInt("code") == 200) root.optJSONObject("data") else null
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun listEntries(path: String): JSONArray? {
        val body = JSONObject()
            .put("path", path)
            .put("password", "")
            .put("page", 1)
            .put("per_page", 0)
            .put("refresh", false)
        return apiData("/api/fs/list", body)?.optJSONArray("content")
    }

    // ============================== Listings ==============================

    override fun popularAnimeRequest(page: Int): Request = listRequest(DEFAULT_FOLDER, page)

    override fun popularAnimeParse(response: Response): AnimesPage = folderPage(response)

    override fun latestUpdatesRequest(page: Int): Request = listRequest(DEFAULT_FOLDER, page)

    override fun latestUpdatesParse(response: Response): AnimesPage = folderPage(response)

    private fun pageOf(response: Response): Int =
        response.request.url.queryParameter("xpage")?.toIntOrNull() ?: 1

    private fun folderPage(response: Response): AnimesPage {
        val root = JSONObject(response.body.string())
        if (root.optInt("code") != 200) return AnimesPage(emptyList(), false)
        val content = root.optJSONObject("data")?.optJSONArray("content")
            ?: return AnimesPage(emptyList(), false)
        val items = collectPlayable(content, currentFolderOf(response))
        return slice(items, pageOf(response))
    }

    /** The folder a list response belongs to is not echoed by the
     *  API; recover it from the request body is impossible, so the
     *  request URL also carries it in a dummy parameter. */
    private fun currentFolderOf(response: Response): String =
        response.request.url.queryParameter("xpath") ?: DEFAULT_FOLDER

    private fun collectPlayable(content: JSONArray, folderPath: String): List<SAnime> {
        val playable = mutableListOf<SAnime>()
        val subdirs = mutableListOf<String>()
        for (i in 0 until content.length()) {
            val e = content.optJSONObject(i) ?: continue
            val entryName = e.optString("name")
            if (entryName.isEmpty()) continue
            if (e.optBoolean("is_dir")) {
                subdirs += entryName
            } else if (isPlayable(entryName)) {
                playable += entryToAnime(joinPath(folderPath, entryName), entryName, e)
            }
        }
        if (playable.isEmpty() && subdirs.isNotEmpty()) {
            // Works-as-subfolders layout (e.g. ASMR labels): flatten
            // one level so the files inside become browsable.
            for (dir in subdirs.take(MAX_SUBDIRS)) {
                val sub = listEntries(joinPath(folderPath, dir)) ?: continue
                for (j in 0 until sub.length()) {
                    val e = sub.optJSONObject(j) ?: continue
                    if (e.optBoolean("is_dir")) continue
                    val entryName = e.optString("name")
                    if (entryName.isNotEmpty() && isPlayable(entryName)) {
                        playable += entryToAnime(
                            joinPath(joinPath(folderPath, dir), entryName),
                            entryName,
                            e,
                        )
                    }
                }
            }
        }
        return playable
    }

    private fun entryToAnime(path: String, fileName: String, e: JSONObject): SAnime {
        return SAnime.create().apply {
            title = fileName.substringBeforeLast('.', fileName)
            url = path
            val thumb = e.optString("thumb")
            if (thumb.isNotEmpty()) thumbnail_url = thumb
        }
    }

    private fun slice(items: List<SAnime>, page: Int): AnimesPage {
        val from = (page - 1) * PAGE_SIZE
        if (from >= items.size) return AnimesPage(emptyList(), false)
        val to = minOf(from + PAGE_SIZE, items.size)
        return AnimesPage(items.subList(from, to), to < items.size)
    }

    // ============================== Search ==============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        if (query.isBlank()) {
            val folder = filters.filterIsInstance<FolderFilter>().firstOrNull()?.path() ?: DEFAULT_FOLDER
            return listFolderRequest(folder, page)
        }
        val body = JSONObject()
            .put("parent", "/")
            .put("keywords", query)
            .put("scope", 0)
            .put("page", 1)
            .put("per_page", 100)
            .put("password", "")
        return apiRequest("/api/fs/search", body, page)
    }

    private fun listFolderRequest(folder: String, page: Int): Request {
        val body = JSONObject()
            .put("path", folder)
            .put("password", "")
            .put("page", 1)
            .put("per_page", 0)
            .put("refresh", false)
        // xpath lets the parse side rebuild full file paths.
        return Request.Builder()
            .url("$baseUrl/api/fs/list?xpage=$page&xpath=${URLEncoder.encode(folder, "UTF-8")}")
            .headers(headers)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        val url = response.request.url
        return if (url.queryParameter("xpath") != null) {
            folderPage(response)
        } else {
            searchPage(response)
        }
    }

    private fun searchPage(response: Response): AnimesPage {
        val root = JSONObject(response.body.string())
        if (root.optInt("code") != 200) return AnimesPage(emptyList(), false)
        val content = root.optJSONObject("data")?.optJSONArray("content")
            ?: return AnimesPage(emptyList(), false)
        val items = mutableListOf<SAnime>()
        for (i in 0 until content.length()) {
            val e = content.optJSONObject(i) ?: continue
            if (e.optBoolean("is_dir")) continue
            val entryName = e.optString("name")
            if (entryName.isEmpty() || !isPlayable(entryName)) continue
            val parent = e.optString("parent", "/")
            items += entryToAnime(joinPath(parent, entryName), entryName, e)
        }
        return slice(items, pageOf(response))
    }

    // ============================== Details ==============================

    override fun animeDetailsRequest(anime: SAnime): Request = getRequest(anime.url)

    override fun animeDetailsParse(response: Response): SAnime {
        val root = JSONObject(response.body.string())
        val data = root.optJSONObject("data")
        val path = pathOf(response)
        val fileName = path.substringAfterLast('/')
        val anime = SAnime.create().apply {
            title = fileName.substringBeforeLast('.', fileName)
            url = path
            genre = path.trim('/').substringBefore('/').takeIf { it.isNotEmpty() }
            status = SAnime.COMPLETED
        }
        if (data != null) {
            val size = formatSize(data.optLong("size"))
            val modified = data.optString("modified").take(10)
            anime.description = listOf(
                "フォルダ: ${path.substringBeforeLast('/')}/",
                "サイズ: $size",
                if (modified.isNotEmpty()) "更新: $modified" else "",
            ).filter { it.isNotEmpty() }.joinToString("\n")
            val thumb = data.optString("thumb")
            if (thumb.isNotEmpty()) anime.thumbnail_url = thumb
        }
        if (anime.thumbnail_url.isNullOrEmpty()) {
            anime.thumbnail_url = posterUrl(path)
        }
        return anime
    }

    /** The site stores "<name>-poster.png" / "<name>-fanart.jpg"
     *  next to each video; resolve one's signed URL via fs/get. */
    private fun posterUrl(videoPath: String): String? {
        val noExt = videoPath.substringBeforeLast('.', videoPath)
        for (candidate in listOf("$noExt-poster.png", "$noExt-fanart.jpg")) {
            val body = JSONObject()
                .put("path", candidate)
                .put("password", "")
            val data = apiData("/api/fs/get", body) ?: continue
            val raw = data.optString("raw_url")
            if (raw.isNotEmpty()) return raw
        }
        return null
    }

    // ============================== Episodes ==============================

    override fun episodeListRequest(anime: SAnime): Request = getRequest(anime.url)

    override fun episodeListParse(response: Response): List<SEpisode> {
        val root = JSONObject(response.body.string())
        if (root.optInt("code") != 200) {
            throw Exception(root.optString("message", "ファイル情報を取得できませんでした"))
        }
        return listOf(
            SEpisode.create().apply {
                name = "Video"
                episode_number = 1f
                url = pathOf(response)
            },
        )
    }

    // ============================== Videos ==============================

    override fun videoListRequest(episode: SEpisode): Request = getRequest(episode.url)

    override fun videoListParse(response: Response): List<Video> {
        val root = JSONObject(response.body.string())
        val data = root.optJSONObject("data")
            ?: throw Exception(root.optString("message", "再生URLを取得できませんでした"))
        val raw = data.optString("raw_url")
        if (raw.isEmpty()) throw Exception("再生URLが空でした")
        return listOf(Video(raw, "Video", raw))
    }

    // ============================== Filters ==============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(FolderFilter())

    class FolderFilter : AnimeFilter.Select<String>("フォルダ", DISPLAY_NAMES) {
        fun path(): String = PATHS[state.coerceIn(0, PATHS.lastIndex)]
    }

    // ============================== Helpers ==============================

    private fun isPlayable(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return ext in PLAYABLE_EXTS
    }

    private fun joinPath(parent: String, name: String): String =
        if (parent.endsWith("/")) parent + name else "$parent/$name"

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1_000_000_000 -> String.format("%.2f GB", bytes / 1_000_000_000.0)
        bytes >= 1_000_000 -> String.format("%.1f MB", bytes / 1_000_000.0)
        bytes >= 1_000 -> String.format("%.1f KB", bytes / 1_000.0)
        else -> "$bytes B"
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val PAGE_SIZE = 24
        private const val MAX_SUBDIRS = 25
        private const val DEFAULT_FOLDER = "/Anime_R18/2025"

        private val PLAYABLE_EXTS = setOf(
            "mp4", "mkv", "avi", "wmv", "mov", "ts", "m2ts", "m4v",
            "webm", "flv", "mp3", "wav", "flac", "m4a", "ogg", "opus",
        )

        private val DISPLAY_NAMES = arrayOf(
            "Anime_R18 / 2025",
            "Anime_R18 / 2024",
            "Anime_R18 / 2023",
            "Anime_R18 / 2022",
            "Anime_R18 / 2021",
            "Anime_R18 / 2020",
            "Anime_R18 / 2019",
            "Anime_R18 / 2018",
            "Anime_R18 / 2017",
            "Anime_R18 / 2016",
            "Anime_R18 / 2015",
            "Anime_R18 / 2014",
            "Anime_R18 / 2013",
            "Anime_R18 / 番外",
            "Anime_R18 / 未分類",
            "Anime_R18 / リクエスト",
            "ASMR",
            "ASMR / DLsite",
            "ASMR / Japanese",
            "ASMR / RJ",
            "ASMR / B-bishop",
            "ASMR / Cosplay",
            "ASMR Record",
            "3D",
            "COS",
            "Pictures",
            "Galgame",
            "黄油(zi0)",
            "Books",
        )

        private val PATHS = arrayOf(
            "/Anime_R18/2025",
            "/Anime_R18/2024",
            "/Anime_R18/2023",
            "/Anime_R18/2022",
            "/Anime_R18/2021",
            "/Anime_R18/2020",
            "/Anime_R18/2019",
            "/Anime_R18/2018",
            "/Anime_R18/2017",
            "/Anime_R18/2016",
            "/Anime_R18/2015",
            "/Anime_R18/2014",
            "/Anime_R18/2013",
            "/Anime_R18/番外",
            "/Anime_R18/未分類",
            "/Anime_R18/リクエスト",
            "/ASMR",
            "/ASMR/DLsite",
            "/ASMR/Japanese",
            "/ASMR/RJ",
            "/ASMR/B-bishop",
            "/ASMR/Cosplay",
            "/ASMR Record",
            "/3D",
            "/COS",
            "/Pictures",
            "/Galgames",
            "/黄油(zi0)",
            "/Books",
        )
    }
}
