package tv.own.owntv.core.epg

/**
 * Playlist guide ids that add a picture-quality tag the guide itself leaves off: the playlist asks
 * for `3sat.de@sd`, the guide lists `3sat.de`. A guide sync stores the base id's programmes under the
 * tagged id as well, so every reader finds them under the channel's own id.
 *
 * Only quality tags count. Any other tag (`@schweiz`) may be a regional or time-shifted schedule of
 * its own and is never folded into its base. A tagged id the guide lists itself keeps its own
 * programmes. All ids are already trimmed and lower-case.
 */
internal object GuideIdVariants {
    private val QUALITY = setOf("sd", "hd", "fhd", "uhd", "4k")

    /** Base id → the [wanted] ids that are that base with a quality tag. */
    fun byBase(wanted: Set<String>): Map<String, List<String>> = wanted.mapNotNull { id ->
        val at = id.lastIndexOf('@')
        if (at > 0 && id.substring(at + 1) in QUALITY) id.substring(0, at) to id else null
    }.groupBy({ it.first }, { it.second })

    /**
     * The ids a programme the guide lists under [key] is stored under: [key] itself when it is wanted
     * ([wanted] null = everything is), plus each tagged variant of it that [listed] — the guide's own
     * channel ids — does not name.
     */
    fun targets(key: String, wanted: Set<String>?, byBase: Map<String, List<String>>, listed: Set<String>): List<String> {
        val own = wanted == null || key in wanted
        val variants = byBase[key]?.filter { it !in listed }
        if (variants.isNullOrEmpty()) return if (own) listOf(key) else emptyList()
        return if (own) listOf(key) + variants else variants
    }
}
