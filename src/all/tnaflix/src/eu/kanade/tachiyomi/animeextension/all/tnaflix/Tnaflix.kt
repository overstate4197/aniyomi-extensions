package eu.kanade.tachiyomi.animeextension.all.tnaflix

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

/**
 * TNAFlix — www.tnaflix.com. A large tube with server-rendered
 * listings: cards are `div[data-vid]` blocks, sections live at
 * /featured, /new and /toprated, categories at /<slug> with sorts
 * /<slug>/featured|most-recent|top-rated, all with path paging
 * (/<path>/<page>); a duration filter rides along as ?d=. Search
 * is GET /search?what=<q>&page=<n> (no category parameter on the
 * site, so a typed query wins and the category only applies to
 * browsing). A video page's <video id="video-player"> carries one
 * <source> per quality: direct time-signed MP4s (the token is not
 * IP-bound; a bare range GET from the build VM answered 206).
 * Details genres are the video's category badges, the author its
 * first channel badge.
 */
class Tnaflix : AnimeHttpSource() {

    override val name = "TNAFlix"

    override val baseUrl = "https://www.tnaflix.com"

    override val lang = "all"

    override val supportsLatest = true

    // The site's WAF answers the app's default identity with
    // intermittent HTTP 429 (seen on-device 2026-12-08 while the
    // same pages answered 200 to every UA from the build VM), so
    // present a current desktop Chrome identity — the same fix
    // that cleared PimpBunny's bot wall.
    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set(
            "User-Agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/131.0.0.0 Safari/537.36",
        )
        .set(
            "Accept",
            "text/html,application/xhtml+xml,application/xml;q=0.9," +
                "image/avif,image/webp,image/apng,*/*;q=0.8",
        )
        .set("Accept-Language", "ja,en-US;q=0.7,en;q=0.3")

    // ============================== Popular / Latest ==============================

    override fun popularAnimeRequest(page: Int): Request =
        GET(browseUrl(page, "", "featured", "all"), headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseListing(response)

    override fun latestUpdatesRequest(page: Int): Request =
        GET(browseUrl(page, "", "most-recent", "all"), headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseListing(response)

    // ============================== Search ==============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val duration = filters.filterIsInstance<DurationFilter>().firstOrNull()
            ?.value() ?: "all"
        if (query.isNotBlank()) {
            val builder = "$baseUrl/search".toHttpUrl().newBuilder()
                .addQueryParameter("what", query.trim())
            if (page > 1) builder.addQueryParameter("page", page.toString())
            if (duration != "all") builder.addQueryParameter("d", duration)
            return GET(builder.build().toString(), headers)
        }
        val category = filters.filterIsInstance<CategoryFilter>().firstOrNull()
            ?.slug().orEmpty()
        val sort = filters.filterIsInstance<SortFilter>().firstOrNull()
            ?.value() ?: "featured"
        return GET(browseUrl(page, category, sort, duration), headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseListing(response)

    /** Listings paginate in the path: page 1 is the bare path. */
    private fun browseUrl(page: Int, category: String, sort: String, duration: String): String {
        val path = if (category.isBlank()) {
            "/" + when (sort) {
                "most-recent" -> "new"
                "top-rated" -> "toprated"
                else -> "featured"
            }
        } else {
            "/$category/$sort"
        }
        val paged = if (page > 1) "$path/$page" else path
        return baseUrl + paged + if (duration != "all") "?d=$duration" else ""
    }

    // ============================== Listing parsing ==============================

    private fun parseListing(response: Response): AnimesPage {
        val document = response.asJsoup()
        val seen = mutableSetOf<String>()
        val anime = mutableListOf<SAnime>()
        document.select("div[data-vid]").forEach { card ->
            val anchor = card.selectFirst("a.thumb") ?: return@forEach
            val href = anchor.attr("abs:href")
            if (href.isBlank() || !seen.add(href)) return@forEach
            val title = card.selectFirst("a.video-title")?.text()?.trim()
                .orEmpty()
            if (title.isBlank()) return@forEach
            val img = anchor.selectFirst("img")
            val thumb = img?.attr("data-src")?.takeIf { it.isNotBlank() }
                ?: img?.attr("src")?.takeIf {
                    it.isNotBlank() && !it.contains("placeholder")
                }
            anime += SAnime.create().apply {
                this.title = title
                setUrlWithoutDomain(href)
                thumbnail_url = thumb
            }
        }
        val url = response.request.url
        val currentPage = url.queryParameter("page")?.toIntOrNull()
            ?: url.encodedPath.trimEnd('/').substringAfterLast('/').toIntOrNull()
            ?: 1
        val hasNext = document.select("ul.pagination a.page-link").any { a ->
            val link = a.attr("abs:href")
            val n = link.substringAfter("page=", "").substringBefore("&").toIntOrNull()
                ?: link.substringBefore('?').trimEnd('/').substringAfterLast('/')
                    .toIntOrNull()
            n != null && n > currentPage
        }
        return AnimesPage(anime, hasNext)
    }

    // ============================== Details ==============================

    override fun animeDetailsParse(response: Response): SAnime {
        val document = response.asJsoup()
        return SAnime.create().apply {
            title = document.selectFirst("h1")?.text()?.trim().orEmpty()
            thumbnail_url = document.selectFirst("video#video-player")
                ?.attr("poster")?.takeIf { it.isNotBlank() }
                ?: document.selectFirst("meta[property=og:image]")
                    ?.attr("content")?.takeIf { it.isNotBlank() }
            val badges = document.select("a[class*=badge]")
            val genres = badges.mapNotNull { a ->
                val slug = a.attr("href")
                    .removePrefix(baseUrl).trim('/')
                if (slug in CATEGORY_SLUGS && !slug.contains('/')) {
                    a.text().trim().ifBlank { null }
                } else {
                    null
                }
            }.distinct()
            if (genres.isNotEmpty()) genre = genres.joinToString(", ")
            author = badges.firstOrNull { a ->
                a.attr("href").contains("/channel/")
            }?.text()?.trim()?.ifBlank { null }
            description = document.selectFirst("meta[property=og:description]")
                ?.attr("content")?.trim()?.ifBlank { null }
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        val title = document.selectFirst("h1")?.text()
            ?.ifBlank { null } ?: "Video"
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
        val seen = mutableSetOf<String>()
        return document.select("video#video-player source")
            .mapNotNull { source ->
                val src = source.attr("abs:src")
                if (src.isBlank() || !seen.add(src)) {
                    null
                } else {
                    val size = source.attr("size").toIntOrNull()
                    Video(src, if (size != null) "${size}p" else "Video", src)
                }
            }
            .sortedByDescending { it.quality.filter { c -> c.isDigit() }.toIntOrNull() ?: 0 }
    }

    // ============================== Filters ==============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        CategoryFilter(),
        SortFilter(),
        DurationFilter(),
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
        fun value(): String = SORTS[state].second
    }

    private class DurationFilter : AnimeFilter.Select<String>(
        "長さ",
        DURATIONS.map { it.first }.toTypedArray(),
    ) {
        fun value(): String = DURATIONS[state].second
    }

    companion object {
        private val SORTS = listOf(
            "おすすめ" to "featured",
            "新着" to "most-recent",
            "高評価" to "top-rated",
        )
        private val DURATIONS = listOf(
            "すべて" to "all",
            "短い（1-3分）" to "short",
            "普通（3-10分）" to "medium",
            "長い（10-30分）" to "long",
            "フル（30分以上）" to "full",
        )
        private val CATEGORIES = listOf(
            "指定なし" to "",
            "Amateur Porn" to "amateur-porn",
            "Anal & Ass Fucking" to "anal-porn",
            "Arabian Porn" to "arabian-porn",
            "Asian Girls Fucking" to "asian-porn",
            "Babes Fucking" to "babe-videos",
            "BBW & Fat Sex" to "bbw-porn",
            "BDSM Porn" to "bdsm-porn",
            "Bizarre Sex" to "bizarre-porn",
            "Blonde Girls Fucking" to "blonde-porn",
            "Blowjobs & Oral Sex" to "blowjob-videos",
            "Brunette Girls Fucking" to "brunette-porn",
            "Bukkake Porn" to "bukkake-porn",
            "Cartoon Sex" to "cartoon-porn",
            "Celebrity" to "celebrity-porn",
            "Classic Adult Videos" to "classic-porn",
            "Porn Compilations" to "porn-compilations",
            "Creampie Sex" to "creampie-videos",
            "Cumshots" to "cum-videos",
            "Czech Porn" to "czech-porn",
            "Double Penetration" to "double-penetration",
            "Ebony Girls Fucking" to "ebony-porn",
            "Euro Porn" to "euro-porn",
            "Facial Cum Shots" to "facial-porn",
            "Fat Girls Fucking" to "fat-porn",
            "Fetish Sex" to "fetish-videos",
            "Fisting Sex" to "fisting-videos",
            "Foot Fetish" to "feet-porn",
            "French Porn" to "french-porn",
            "Gang Bang Fucking" to "gang-bang",
            "Gay / Bi-Male Sex" to "gay-porn",
            "German Porn" to "german-porn",
            "Granny Sex" to "granny-porn",
            "Group Sex" to "group-sex",
            "Hairy Girls Fucking" to "hairy-porn",
            "Handjobs Porn" to "handjobs-porn",
            "Hardcore Porn Videos" to "hardcore-porn",
            "HD Porn" to "hd-videos",
            "Hentai Sex Movies" to "hentai-porn",
            "Homemade Porn" to "homemade-porn",
            "Huge Cocks" to "big-cock",
            "Huge Tits" to "big-boobs",
            "Indian Girls Fucking" to "indian-porn",
            "Interracial Porn" to "interracial-porn",
            "Japanese porn" to "japanese-porn",
            "Latina Girls Fucking" to "latina-porn",
            "Lesbian Sex" to "lesbian-porn",
            "Massage Porn" to "massage-porn",
            "Masturbating" to "masturbation-videos",
            "Mature Sex" to "mature-porn",
            "MILF" to "milf-porn",
            "Oral Sex" to "oral-sex",
            "Petite Girls Fucking" to "petite-porn",
            "Piss Porn" to "piss-videos",
            "POV Sex Videos" to "pov-porn",
            "Pregnant" to "pregnant-porn",
            "Public Sex Videos" to "public-porn",
            "Reality Porn" to "reality-porn",
            "Redhead Girls Fucking" to "redhead-porn",
            "Russian Porn" to "russian-porn",
            "Sex Toys" to "toy-videos",
            "Shemale/Trans Sex" to "shemale-porn",
            "Softcore Porn" to "softcore-videos",
            "Solo Porn" to "solo-porn",
            "Spanking Videos" to "spanking-videos",
            "Squirting Videos" to "squirting-videos",
            "Storyline Sex" to "storyline-porn",
            "Strapon Sex" to "strapon-sex",
            "Teens" to "teen-porn",
            "Thai Porn" to "thai-porn",
            "Threesome Sex" to "threesome-sex",
            "Vintage Sex" to "vintage-sex",
            "VR Porn" to "vr-porn",
            "Webcam Shows" to "webcam-shows",
        )
        private val CATEGORY_SLUGS = CATEGORIES.map { it.second }
            .filter { it.isNotBlank() }.toSet()
    }
}
