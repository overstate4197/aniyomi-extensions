package eu.kanade.tachiyomi.animeextension.all.av01

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject

/**
 * AV01 (av01.tv / www.av01.media) — the site is a JS SPA backed by a
 * public JSON API under /api/v1; listings, search and details all come
 * from that API, and playback is a plain HLS master playlist per video.
 */
class Av01 : AnimeHttpSource() {

    override val name = "AV01"

    override val baseUrl = "https://www.av01.media"

    override val lang = "all"

    override val supportsLatest = true

    private val apiBase = "$baseUrl/api/v1"

    /**
     * The site's media and stream endpoints bounce requests that arrive
     * without a same-site Referer (direct hits get redirected to the top
     * page), so every request from this source carries one.
     */
    override fun headersBuilder() = super.headersBuilder()
        .set("Referer", "$baseUrl/")

    // ============================== Popular / Latest ==============================

    override fun popularAnimeRequest(page: Int): Request =
        GET("$apiBase/videos/types/hottest?page=$page&limit=$PAGE_SIZE", headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseVideoList(response)

    override fun latestUpdatesRequest(page: Int): Request =
        GET("$apiBase/videos/types/latest?page=$page&limit=$PAGE_SIZE", headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseVideoList(response)

    // ============================== Search ==============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val makerId = filters.filterIsInstance<MakerFilter>().firstOrNull()?.makerId() ?: 0
        val actressId = filters.filterIsInstance<ActressFilter>().firstOrNull()?.actressId() ?: 0
        val tagId = filters.filterIsInstance<TagFilter>().firstOrNull()?.tagId() ?: 0
        val selected = listOf(makerId, actressId, tagId).count { it > 0 }
        // Two or more dimensions (or one dimension plus a text query) go
        // through complex_search, which ANDs the filters together.
        if (selected >= 2 || (selected == 1 && query.isNotBlank())) {
            val filterJson = JSONObject()
            if (tagId > 0) filterJson.put("tags", org.json.JSONArray().put(tagId))
            if (makerId > 0) filterJson.put("makers", org.json.JSONArray().put(makerId))
            if (actressId > 0) {
                filterJson.put("included_actresses", org.json.JSONArray().put(actressId))
                filterJson.put("actress_logic", "or")
            }
            val body = JSONObject()
                .put("query", query.trim())
                .put("filters", filterJson)
                .put(
                    "pagination",
                    JSONObject()
                        .put("page", page)
                        .put("limit", PAGE_SIZE),
                )
                .put(
                    "sort",
                    JSONObject()
                        .put("field", "latest")
                        .put("order", "desc"),
                )
                .toString()
                .toRequestBody(JSON_MEDIA_TYPE)
            return Request.Builder()
                .url("$apiBase/videos/complex_search?lang=jp")
                .post(body)
                .headers(headers)
                .build()
        }
        // A single selected dimension browses that listing directly.
        if (makerId > 0) {
            return GET("$apiBase/videos/maker/$makerId?page=$page&limit=$PAGE_SIZE", headers)
        }
        if (actressId > 0) {
            return GET("$apiBase/videos/actress/$actressId?page=$page&limit=$PAGE_SIZE", headers)
        }
        if (tagId > 0) {
            return GET("$apiBase/videos/tag/$tagId?page=$page&limit=$PAGE_SIZE", headers)
        }
        val body = JSONObject()
            .put("query", query.trim())
            .put(
                "pagination",
                JSONObject()
                    .put("page", page)
                    .put("limit", PAGE_SIZE),
            )
            .toString()
            .toRequestBody(JSON_MEDIA_TYPE)
        return Request.Builder()
            .url("$apiBase/videos/search?lang=jp")
            .post(body)
            .headers(headers)
            .build()
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseVideoList(response)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(TagFilter(), MakerFilter(), ActressFilter())

    private class TagFilter : AnimeFilter.Select<String>("タグ", TAG_NAMES) {
        fun tagId(): Int = TAG_IDS[state]
    }

    private class MakerFilter : AnimeFilter.Select<String>("メーカー", MAKER_NAMES) {
        fun makerId(): Int = MAKER_IDS[state]
    }

    private class ActressFilter : AnimeFilter.Select<String>("女優", ACTRESS_NAMES) {
        fun actressId(): Int = ACTRESS_IDS[state]
    }

    private fun parseVideoList(response: Response): AnimesPage {
        val root = JSONObject(response.body.string())
        val videos = root.optJSONArray("videos") ?: return AnimesPage(emptyList(), false)
        val items = mutableListOf<SAnime>()
        for (i in 0 until videos.length()) {
            val video = videos.getJSONObject(i)
            val id = video.optInt("id")
            if (id == 0) continue
            val dvdId = video.optString("dvd_id")
            val title = video.optString("title").ifBlank { dvdId }
            if (title.isBlank()) continue
            items += SAnime.create().apply {
                this.title = title
                setUrlWithoutDomain(videoPagePath(id, dvdId))
                thumbnail_url = thumbnailUrl(id)
            }
        }
        val pagination = root.optJSONObject("pagination")
        val hasNextPage = pagination != null &&
            pagination.optInt("page") < pagination.optInt("totalPages")
        return AnimesPage(items, hasNextPage)
    }

    // ============================== Details ==============================

    override fun animeDetailsRequest(anime: SAnime): Request =
        GET("$apiBase/videos/${videoIdFromUrl(anime.url)}", headers)

    override fun animeDetailsParse(response: Response): SAnime {
        val video = JSONObject(response.body.string())
        val id = video.optInt("id")
        val dvdId = video.optString("dvd_id")
        return SAnime.create().apply {
            title = video.optString("title").ifBlank { dvdId }
            setUrlWithoutDomain(videoPagePath(id, dvdId))
            thumbnail_url = thumbnailUrl(id)
            description = video.optString("description").trim().ifBlank { null }
            val tags = mutableListOf<String>()
            val tagArray = video.optJSONArray("tags")
            if (tagArray != null) {
                for (i in 0 until tagArray.length()) {
                    tagArray.getJSONObject(i).optString("name")
                        .takeIf { it.isNotBlank() }?.let { tags += it }
                }
            }
            genre = tags.distinct().joinToString()
            author = video.optString("maker").ifBlank { null }
            val actresses = mutableListOf<String>()
            val actressArray = video.optJSONArray("actresses")
            if (actressArray != null) {
                for (i in 0 until actressArray.length()) {
                    actressArray.getJSONObject(i).optString("name")
                        .takeIf { it.isNotBlank() }?.let { actresses += it }
                }
            }
            artist = actresses.distinct().joinToString().ifBlank { null }
            status = SAnime.COMPLETED
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListRequest(anime: SAnime): Request =
        GET("$apiBase/videos/${videoIdFromUrl(anime.url)}", headers)

    override fun episodeListParse(response: Response): List<SEpisode> {
        val video = JSONObject(response.body.string())
        val id = video.optInt("id")
        val dvdId = video.optString("dvd_id")
        return listOf(
            SEpisode.create().apply {
                name = dvdId.ifBlank { "Video" }
                episode_number = 1F
                setUrlWithoutDomain(videoPagePath(id, dvdId))
            },
        )
    }

    // ============================== Videos ==============================

    override fun videoListRequest(episode: SEpisode): Request =
        GET(
            "$apiBase/videos/${videoIdFromUrl(episode.url)}/manifest/master.m3u8",
            videoHeaders(episode),
        )

    override fun videoListParse(response: Response): List<Video> {
        val headers = response.request.headers
        val masterUrl = response.request.url.toString()
        val body = response.body.string()

        // Primary path (what the web player does): first call cdn-access on
        // the CDN host to obtain an IP-bound access token (this also opens
        // the CDN gate for this client), then serve the manifest variants
        // from the CDN host with that token appended. Serving the same
        // playlists from the web host, or the token-signed /fmp4/ files,
        // is refused by the CDN ("Forbidden Resource Pattern" / 403).
        val videoId = VIDEO_PATH_ID_REGEX.find(masterUrl)?.groupValues?.get(1)
        if (videoId != null) {
            val token = runCatching { cdnAccessToken(videoId) }.getOrNull()
            if (token != null) {
                val signed = signedManifestVideos(body, masterUrl, token, headers)
                if (signed.isNotEmpty()) return signed
            }
        }

        // Fallback: the unsigned master manifest itself.
        val videos = mutableListOf<Video>()
        if (body.contains("#EXT-X-STREAM-INF")) {
            val playlistUrl = masterUrl.toHttpUrl()
            var pendingHeight: Int? = null
            for (line in body.lines()) {
                val trimmed = line.trim()
                if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                    pendingHeight = Regex("""RESOLUTION=\d+x(\d+)""").find(trimmed)
                        ?.groupValues?.get(1)?.toIntOrNull()
                } else if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                    val variantUrl = playlistUrl.resolve(trimmed)?.toString() ?: continue
                    val quality = pendingHeight?.let { "${it}p" } ?: "Video"
                    videos += Video(variantUrl, quality, variantUrl, headers)
                    pendingHeight = null
                }
            }
        }
        videos += Video(masterUrl, name, masterUrl, headers)
        return videos
    }

    /**
     * Obtains the CDN access token for a video from the CDN host itself
     * (the web app calls cdn-access on its apiUrlAlt, customers.iw01.xyz).
     */
    private fun cdnAccessToken(videoId: String): String? {
        val geo = geo() ?: return null
        val builder = "$CDN_API_BASE/videos/$videoId/cdn-access".toHttpUrl().newBuilder()
            .addQueryParameter("token_v2", geo.tokenV2)
            .addQueryParameter("expires", geo.expires.toString())
            .addQueryParameter("ip", geo.ip)
        if (geo.comp) builder.addQueryParameter("comp", "true")
        val response = client.newCall(GET(builder.build().toString(), headers)).execute()
        return JSONObject(response.body.string()).optString("access_token").ifBlank { null }
    }

    /**
     * Rebuilds the manifest's variant URLs on the CDN host with the access
     * token appended — the only form the CDN accepts for playback.
     */
    private fun signedManifestVideos(
        body: String,
        masterUrl: String,
        token: String,
        headers: okhttp3.Headers,
    ): List<Video> {
        val master = masterUrl.toHttpUrl()
        fun rebase(url: okhttp3.HttpUrl): String = url.newBuilder()
            .scheme("https")
            .host(CDN_HOST)
            .addQueryParameter("access_token", token)
            .build()
            .toString()

        if (!body.contains("#EXT-X-STREAM-INF")) {
            val url = rebase(master)
            return listOf(Video(url, name, url, headers))
        }
        val videos = mutableListOf<Video>()
        var pendingHeight: Int? = null
        for (line in body.lines()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                pendingHeight = Regex("""RESOLUTION=\d+x(\d+)""").find(trimmed)
                    ?.groupValues?.get(1)?.toIntOrNull()
            } else if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                val variant = master.resolve(trimmed) ?: continue
                val url = rebase(variant)
                val quality = pendingHeight?.let { "${it}p" } ?: "Video"
                videos += Video(url, quality, url, headers)
                pendingHeight = null
            }
        }
        return videos
    }

    // ============================== Helpers ==============================

    /** Stream requests are referer-checked against the video page itself. */
    private fun videoHeaders(episode: SEpisode) = headers.newBuilder()
        .set("Referer", baseUrl + episode.url)
        .build()

    private fun videoPagePath(id: Int, dvdId: String): String {
        val slug = dvdId.lowercase().ifBlank { "video" }
        return "/jp/video/$id/$slug"
    }

    /**
     * Covers are served in the web player's signed form:
     * /media/videos/tmb/<id>/1.jpg/format=webp/wlv=480?access_token=<JWT>
     * on the static host. Without the token the CDN refuses or redirects.
     */
    private fun thumbnailUrl(id: Int): String {
        val signed = "$COVER_BASE/media/videos/tmb/$id/1.jpg/format=webp/wlv=480"
        val token = geo()?.accessToken
        return if (token != null) "$signed?access_token=$token" else "$baseUrl/media/videos/tmb/$id/1.jpg"
    }

    // ============================== Geo session ==============================

    private data class Geo(
        val tokenV2: String,
        val accessToken: String,
        val expires: Long,
        val ip: String,
        val comp: Boolean,
    )

    @Volatile
    private var cachedGeo: Geo? = null

    /**
     * The site gates its media CDN with tokens bound to the client's IP,
     * issued by the geo endpoint (the same one the web app boots from).
     * Tokens live ~30 minutes; cache until shortly before expiry.
     */
    private fun geo(): Geo? {
        val nowSeconds = System.currentTimeMillis() / 1000
        cachedGeo?.let { if (it.expires - nowSeconds > 120) return it }
        return runCatching {
            val body = client.newCall(GET(GEO_URL, headers)).execute().body.string()
            val json = JSONObject(body)
            Geo(
                tokenV2 = json.getString("token_v2"),
                accessToken = json.getString("access_token"),
                expires = json.getString("expires").toLong(),
                ip = json.getString("ip"),
                comp = json.optBoolean("comp"),
            ).also { cachedGeo = it }
        }.getOrNull()
    }

    private fun videoIdFromUrl(url: String): String =
        VIDEO_ID_REGEX.find(url)?.groupValues?.get(1) ?: url

    companion object {
        // All 120 tags from GET /api/v1/tags/by-video-count (2026-11-29),
        // ordered by video count. Index 0 = no tag selected.
        private val TAG_NAMES = arrayOf("指定なし", "ハイビジョン", "中出し", "独占配信", "単体作品", "巨乳", "素人", "人妻・主婦", "4K", "ハメ撮り", "フェラ", "美少女", "熟女", "スレンダー", "美乳", "痴女", "主観", "寝取り・寝取られ・NTR", "3P・4P", "潮吹き", "個撮", "4時間以上作品", "淫乱・ハード系", "パイズリ", "騎乗位", "女子校生", "妄想族", "パイパン", "ドラマ", "巨尻", "顔射", "尻フェチ", "コスプレ", "不倫", "制服", "お姉さん", "アクメ・オーガズム", "ナンパ", "ドキュメンタリー", "デジモ", "イラマチオ", "女子大生", "OL", "オナニー", "キス・接吻", "ギャル", "手コキ", "羞恥", "近親相姦", "盗撮・のぞき", "デビュー作品", "乱交", "ベスト・総集編", "その他フェチ", "ローション・オイル", "企画", "おもちゃ", "アナル", "辱め", "ごっくん", "ブランドストア30％OFF☆", "脚フェチ", "貧乳・微乳", "顔出し", "バック", "淫語", "拘束", "エステ", "デカチン・巨根", "LADAモザイク破壊", "クンニ", "アイドル・芸能人", "マッサージ・リフレ", "ぶっかけ", "電マ", "パンスト・タイツ", "レズビアン", "イメージビデオ", "学生服", "姉・妹", "アナルセックス", "M男", "ぽっちゃり", "キャバ嬢・風俗嬢", "放尿・お漏らし", "M女", "長身", "小柄", "野外・露出", "SM", "温泉", "鬼畜", "ミニ系", "童貞", "若妻・幼妻", "汗だく", "職業色々", "エマニエル", "縛り・緊縛", "女教師", "水着", "パンチラ", "バイブ", "ニューハーフ", "局部アップ", "看護婦・ナース", "競泳・スクール水着", "超乳", "レズキス", "女装・男の娘", "ハーレム", "個人撮影", "セクシー", "お母さん", "ビッチ", "孕ませ", "ギリモザ", "初撮り", "指マン", "顔面騎乗", "メイド")
        private val TAG_IDS = intArrayOf(0, 314590, 1, 314849, 5, 2, 424, 3, 527309, 314685, 166, 94, 599, 59, 60, 26, 280, 6, 4, 127, 1453138, 314727, 179, 13, 106, 137, 314875, 105, 309, 107, 353, 104, 663, 1928, 559, 71, 313783, 2140, 61, 315523, 214, 287, 560, 423, 653, 157, 147, 93, 115, 421, 314812, 73, 314726, 315074, 177, 96, 625, 375, 213, 72, 437642, 515, 1488, 1453942, 313199, 235, 50, 615, 422, 3583787, 1521, 259, 616, 391, 311, 703, 2439, 314765, 138, 15, 1590, 267, 1150, 14, 148, 326251, 83, 1487, 2264, 1398, 377, 3948, 116, 475, 84, 139, 3130, 316023, 777, 215, 1426, 248, 95, 378, 13820, 575, 693, 6832, 2438, 376, 1116, 3583802, 43530, 1182, 17202, 19932, 315032, 1453202, 849, 103, 165)

        private val MAKER_NAMES = arrayOf("指定なし", "FC2", "SODクリエイト", "ムーディーズ", "マドンナ", "プレステージ", "エスワン ナンバーワンスタイル", "アイデアポケット", "アタッカーズ", "Hunter", "DOC", "ダスッ！", "センタービレッジ", "グローリークエスト", "セレブの友", "FALENO", "プラネットプラス", "ナチュラルハイ", "本中", "VENUS", "ディープス", "Fitch", "First Star", "kawaii", "プレステージプレミアム(PRESTIGE PREMIUM)", "MERCURY（マーキュリー）", "ワンズファクトリー", "タカラ映像", "ナンパTV", "クリスタル映像", "プレミアム", "TAMEIKE", "HMN WORKS", "E-BODY", "桃太郎映像出版", "ビッグモーカル", "ケイ・エム・プロデュース", "無垢", "OPPAI", "オーロラプロジェクト・アネックス", "ルビー", "赤面女子", "REbecca", "AVS collector’s", "俺の素人-Z-", "アイエナジー", "レアルワークス", "S-Cute", "マックスエー", "カリビアンコム", "DAHLIA", "JET映像", "ながえスタイル", "パコパコ団とゆかいな仲間たち/妄想族", "h.m.p", "BALTAN＜バルタン＞", "痴女ヘブン", "MBM", "親父の個撮", "NPJ", "山と空/妄想族", "ドグマ", "ケー・トライブ", "シロウトTV", "FALENO TUBE", "パラダイステレビ", "かぐや姫Pt/妄想族", "アロマ企画", "ラグジュTV", "マザー", "S級素人", "ネクスト", "ルナティックス", "Heyzo", "ABC/妄想族", "ワープエンタテインメント", "ホットエンターテイメント", "ロイヤル", "SWITCH", "ROCKET", "OFFICE K’S", "アキノリ", "サディスティックヴィレッジ", "DANDY", "素人ホイホイ", "SEX Agent/妄想族", "BAZOOKA", "スパイスビジュアル", "ONETIME", "アリスJAPAN", "ビビアン", "グローバルメディアエンタテインメント", "なでしこ", "グレイズ", "マキシング", "TMA", "プリモ", "えむっ娘ラボ", "KANBi", "変態紳士倶楽部", "KSB企画/エマニエル", "デジタルアーク", "ドリームチケット", "レイディックス", "三和出版", "スクープ", "サディヴィレナウ！", "kira☆kira", "エムズビデオグループ", "はじめ企画", "LEO", "FunCity/妄想族", "エロタイム", "ゴーゴーズ", "キチックス/妄想族", "プラム", "MARRION", "Mr.michiru", "ヒビノ", "FAプロ", "素人CLOVER", "素人39", "ミル", "カルマ", "STAR PARADISE", "豊彦", "ゑびすさん/妄想族", "MILK", "INTEC Inc", "ハメドリネットワーク2nd", "ROOKIE", "SILK LABO", "Jackson", "人妻花園劇場", "姦乱者/妄想族", "黒船", "MOON FORCE", "U＆K", "宇宙企画", "GIGA", "しろうとまんまん", "ま○こ銀行", "あいすまん", "まんまんランド", "チキチキカマー/妄想族", "ハラスメント", "シネマジック", "グラフィティジャパン", "ミセスの素顔/エマニエル", "ティーチャー/妄想族", "NON", "有閑ミセス/エマニエル", "I.B.WORKS", "グローバルメディアアネックス", "えろだるま/エマニエル", "コスモス映像", "MEGAMI", "カムカムぴゅっ！", "BOTAN", "はめちゃん。", "木曜だヨ！全員集合っ！！", "全日本カメコ協同組合/妄想族", "ボニータ/妄想族", "BabyEntertainment", "熟女JAPAN", "HALENTINO/妄想族", "なまなま", "Aircontrol", "ひよこ", "Mellow Moon（メロウムーン）", "人妻援護会/エマニエル", "素人ホイホイ/妄想族", "レッド", "SHIGEKI", "バビロン/妄想族", "ノースキンズ", "ブロッコリー/妄想族", "光夜蝶", "Hsoda", "million", "オルスタックソフト", "BeFree", "ピーターズ", "フェチ眼", "Materiall", "ロータス", "M男パラダイス", "インディ", "熟女LABO", "ONE MORE", "蜃気楼", "いきなりエロざんまい", "グーニーズ", "舞ワイフ", "Yellow Moon（イエロームーン）", "ギャラリー", "クィーンロード", "恋愛カノジョ", "熟女はつらいよ/熟女卍", "電脳ラスプーチン", "オリンポス")
        private val MAKER_IDS = intArrayOf(0, 52660, 66, 14, 112, 31, 77, 43, 588, 911, 28675, 110, 513, 79, 283, 14850, 681, 504, 235, 234, 40, 733, 255, 124, 30239, 310, 1, 2155, 35917, 1119, 603, 177, 29408, 34, 1492, 1769, 63, 954, 84, 33, 680, 6757, 59, 1024, 58895, 827, 57, 13305, 109, 149, 28854, 611, 3140, 640, 571, 73, 384, 37833, 68, 266, 1403, 2621, 286, 44385, 36733, 1543, 2023, 2342, 30233, 18056, 71, 69586, 16384, 146, 2624, 277, 3149, 18115, 70, 826, 1490, 64, 61, 56, 39421, 11006, 19488, 19776, 28731, 530, 612, 3612, 3080, 1771, 83, 308, 18823, 141, 9625, 698, 14674, 285, 303, 11567, 29405, 75, 22467, 388, 230, 6993, 685, 68767, 1568, 11668, 226, 631, 897, 271, 269, 6190, 40726, 39942, 910, 2310, 798, 20489, 20366, 1944, 16823, 30240, 231, 54, 35960, 791, 7844, 36586, 36143, 17669, 18869, 28562, 35959, 19379, 46173, 37125, 233, 89370, 21596, 19824, 229, 17159, 1943, 20375, 2077, 16632, 58752, 1707, 15491, 30189, 54305, 28168, 8792, 13789, 47793, 284, 20684, 29175, 92618, 65, 8406, 23506, 1537, 19922, 268, 93229, 22142, 54300, 825, 1571, 99830, 157827, 9008, 634, 847, 18788, 41375, 3069, 23116, 40728, 7062, 37843, 26466, 42957, 48673, 94330, 20710, 121978, 23091, 38658, 1360, 44460, 103905)

        private val ACTRESS_NAMES = arrayOf("指定なし", "波多野結衣", "松本いちか", "新村あかり", "森沢かな（飯岡かなこ）", "美園和花", "木下ひまり（花沢ひまり）", "弥生みづき", "皆月ひかる", "天馬ゆい", "渚みつき", "大槻ひびき", "浜崎真緒", "乙アリス", "倉本すみれ", "沙月恵奈", "吉根ゆりあ", "椿りか", "姫咲はな", "田中ねね", "末広純", "有村のぞみ", "美谷朱音（美谷朱里）", "美咲かんな", "北野未奈", "篠田ゆう", "森日向子", "さつき芽衣", "枢木あおい", "AIKA", "東條なつ", "逢沢みゆ", "冬愛ことね", "月野かすみ", "柏木こなつ", "北岡果林", "辻井ほのか", "有岡みう", "黒川すみれ", "新井リマ", "羽月乃蒼", "一条みお", "佐藤ののか（加藤ももか）", "藤森里穂", "橘メアリー", "小早川怜子", "由良かな", "望月あやか", "翔田千里", "永瀬ゆい", "百永さりな", "都月るいさ", "深田えいみ", "蓮実クレア", "推川ゆうり", "小野坂ゆいか", "宍戸里帆", "JULIA", "稲場るか", "天月あず", "八乃つばさ", "小那海あや", "宝田もなみ", "通野未帆", "鈴木真夕", "君島みお", "若宮はずき", "五日市芽依", "本真ゆり", "水端あさみ", "松本菜奈実", "優梨まいな", "小梅えな", "宮沢ちはる", "月乃ルナ", "春陽モカ", "川上ゆう（森野雫）", "逢見リカ", "花音うらら", "葵百合香", "花狩まい", "みひな （あずみひな、永井みひな）", "胡桃さくら", "小花のん", "あおいれな", "神宮寺ナオ", "皆瀬あかり", "春菜はな", "宮西ひかる", "水原みその", "紗々原ゆり", "夕季ちとせ", "紺野ひかる", "真木今日子", "向井藍", "宮城りえ", "楪カレン", "高瀬りな", "明里つむぎ", "椎名そら", "倉木しおり", "宮城りえ", "今井夏帆", "岬あずさ", "明里つむぎ", "友田彩也香", "尾崎えりか", "倉木しおり", "若宮穂乃", "横宮七海", "Nia（伊東める）", "塚田詩織", "佐伯由美香", "本田瞳", "根尾あかり", "有加里ののか", "九井スナオ", "斎藤あみり", "工藤ララ", "竹内有紀", "松井日奈子", "加藤ツバキ（夏樹カオル）", "泉りおん", "大浦真奈美", "織田真子", "七沢みあ", "奏音かのん", "虹村ゆみ", "石原希望", "倉多まお", "永井マリア", "結城りの", "佐々木あき", "水川潤", "夢乃あいか", "妃ひかり", "加賀美さら", "凛音とうか", "宇流木さらら", "彩月七緒", "佐山愛", "加藤あやの", "水川スミレ", "よしい美希（伊沢涼子、吉井美希）", "八木奈々", "小野六花", "夏川あゆみ", "久留木玲", "有坂深雪", "希島あいり", "流川莉央", "武藤あやか", "希咲那奈", "羽生アリサ（羽生ありさ）", "百瀬あすか", "葉山さゆり", "玉木くるみ", "本庄鈴", "七瀬アリス", "山岸あや花（山岸逢花）", "星あめり", "堀北実来（櫻茉日）", "望月つぼみ", "月野江すい", "初川みなみ", "西村ニーナ", "涼花くるみ", "美丘さとみ", "那賀崎ゆきね", "永野つかさ", "二葉エマ", "音琴るい", "星乃夏月", "夕美しおん", "伊藤舞雪", "もなみ鈴", "辻さくら", "葵つかさ", "野々浦暖", "美波こづえ", "西野絵美", "前田美波", "小坂ひまり", "成宮いろは", "市来まひろ", "逢月ひまり", "北条麻妃", "水卜さくら", "白峰ミウ", "花守夏歩", "あべみかこ", "河合あすな", "奥田咲", "前乃菜々", "綾瀬こころ", "藤井レイラ", "白石もも", "糸井瑠花", "小松杏", "天然美月（天然かのん）", "佳苗るか")
        private val ACTRESS_IDS = intArrayOf(0, 13, 48122, 5041, 1746, 3884, 64774, 45645, 1534, 133503, 21089, 1261, 20, 98547, 189170, 89241, 39834, 70556, 70340, 66909, 282621, 94, 430, 2815, 122108, 18, 72273, 73633, 152, 4088, 59318, 548049, 28917, 86690, 217208, 585000, 50535, 95286, 15775, 136865, 510712, 1728, 1798, 62536, 4663, 936, 286035, 47681, 940, 37662, 150206, 356025, 18373, 1033, 189, 601693, 257791, 15, 27588, 468965, 208, 541639, 1, 7468, 556, 61, 77923, 513756, 1419, 308181, 222, 476, 44681, 632, 25447, 582684, 182, 33689, 54685, 483, 122167, 37, 251738, 190270, 626, 1366, 265577, 73, 230560, 160176, 948, 78811, 157, 2950, 2677, 403067, 111134, 96279, 110, 23, 148, 403067, 21581, 19539, 110, 2054, 377262, 148, 19094, 134153, 127031, 4838, 63350, 106535, 33367, 318295, 522824, 47802, 129673, 43119, 592252, 19306, 4371, 13623, 393, 462, 42641, 615763, 69033, 3038, 34742, 153365, 45, 366177, 214, 46304, 70466, 226, 547306, 565427, 397, 2709, 644, 4699, 52240, 66653, 343798, 43659, 1410, 395, 322215, 2951, 284131, 63360, 82795, 495931, 354, 1794, 83008, 150, 13983, 343874, 496149, 542867, 67, 5170, 66528, 310613, 588939, 52786, 77790, 279825, 360732, 17226, 280, 48900, 119143, 220, 24969, 117242, 360779, 387803, 579158, 7871, 94758, 311821, 313, 466, 104025, 664569, 610, 1446, 1521, 75529, 326187, 169072, 526856, 643841, 123707, 174236, 75)

        private const val PAGE_SIZE = 20
        private const val GEO_URL = "https://files.iw01.xyz/edge/geo.js?json"
        private const val COVER_BASE = "https://static.av01.tv"
        private const val CDN_HOST = "customers.iw01.xyz"
        private const val CDN_API_BASE = "https://customers.iw01.xyz/api/v1"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val VIDEO_ID_REGEX = Regex("""/video/(\d+)""")
        private val VIDEO_PATH_ID_REGEX = Regex("""/videos/(\d+)/""")
    }
}
