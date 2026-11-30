package eu.kanade.tachiyomi.animeextension.all.nyaa78

import eu.kanade.tachiyomi.animeextension.all.porn78.Porn78

/**
 * Nyaa78 (nyaa.porn78.info) — the Chinese-amateur subsite of
 * porn78.info, running the identical custom PHP system (same URL
 * layout, same GetLookOnlineAllLinks -> mixdrop -> signed MP4
 * playback chain, same caveats). Only the host, the catalog and
 * one extra content type (selfie) differ, so everything else is
 * inherited from [Porn78].
 */
class Nyaa78 : Porn78() {

    override val name = "Nyaa78"

    override val baseUrl = "https://nyaa.porn78.info"

    override val types: List<Pair<String, String>> = TYPES + listOf(
        "Selfie" to "selfie",
    )
}
