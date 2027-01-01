package tv.own.owntv.core.timeshift

import tv.own.owntv.core.player.TrackLanguages
import java.util.Locale

/**
 * Which variant of a master playlist to save, and which separate sound belongs to it.
 *
 * **One variant, fixed at the start.** A copy is one continuous stream; switching quality in the middle
 * would change the codec setup under the player. A variant whose sound is a playlist of its own is silent
 * when only the variant is saved, so its sound is always named beside it.
 */
internal object HlsMaster {

    data class Variant(val uri: String, val bandwidth: Long, val height: Int?, val audioGroup: String?)

    /** One `#EXT-X-MEDIA` sound. Without a [uri] it is inside the variant itself. */
    data class Rendition(val group: String, val name: String?, val language: String?, val uri: String?, val default: Boolean)

    /** What to save. [sound] is null when the variant carries its own. */
    data class Choice(val variant: Variant, val sound: Rendition?)

    fun isMaster(text: String): Boolean = text.contains("#EXT-X-STREAM-INF")

    fun variants(text: String): List<Variant> {
        val out = mutableListOf<Variant>()
        var pending: String? = null
        text.lineSequence().map { it.trim() }.forEach { line ->
            when {
                line.startsWith("#EXT-X-STREAM-INF:") -> pending = line.substringAfter(':')
                line.isEmpty() || line.startsWith("#") -> Unit
                pending != null -> {
                    val attrs = pending
                    out += Variant(
                        uri = line,
                        bandwidth = attribute(attrs, "BANDWIDTH")?.toLongOrNull() ?: 0L,
                        height = attribute(attrs, "RESOLUTION")?.substringAfter('x', "")?.toIntOrNull(),
                        audioGroup = attribute(attrs, "AUDIO"),
                    )
                    pending = null
                }
            }
        }
        return out
    }

    fun renditions(text: String): List<Rendition> =
        text.lineSequence().map { it.trim() }
            .filter { it.startsWith("#EXT-X-MEDIA:") }
            .map { it.substringAfter(':') }
            .filter { attribute(it, "TYPE").equals("AUDIO", ignoreCase = true) }
            .mapNotNull {
                Rendition(
                    group = attribute(it, "GROUP-ID") ?: return@mapNotNull null,
                    name = attribute(it, "NAME"),
                    language = attribute(it, "LANGUAGE"),
                    uri = attribute(it, "URI"),
                    default = attribute(it, "DEFAULT").equals("YES", ignoreCase = true),
                )
            }
            .toList()

    /** The sounds [variant] needs a playlist of its own for; empty when it carries sound itself. */
    private fun separateSounds(variant: Variant, all: List<Rendition>): List<Rendition> {
        val group = all.filter { it.group == variant.audioGroup }
        // One without an address is the sound inside the variant; one with the variant's own address is a
        // sound-only channel naming itself.
        return if (group.any { it.uri == null || it.uri == variant.uri }) emptyList() else group
    }

    /**
     * What the rewind buffer saves: the best variant within [maxHeight] (the Settings quality limit, null
     * for none) that carries its own sound, the smallest one when all are above the limit.
     *
     * With only separate sound the best variant is taken together with it, but only when there is a single
     * sound: the copy holds one, and a viewer must not lose the choice of language the channel gives when
     * it is played directly. Null then, and the channel plays the ordinary way.
     */
    fun chooseForRewind(text: String, maxHeight: Int?): Choice? {
        val all = renditions(text)
        val (muxed, separate) = variants(text).partition { separateSounds(it, all).isEmpty() }
        best(muxed, maxHeight)?.let { return Choice(it, null) }
        val variant = best(separate, maxHeight) ?: return null
        return separateSounds(variant, all).singleOrNull()?.let { Choice(variant, it) }
    }

    /**
     * What a recording saves: the best quality there is. A variant with its own sound is preferred unless
     * that costs quality. Among separate sounds: [language] first, then the default, then the first listed.
     * [previous] is what this recording already saves, kept for as long as the master lists it.
     */
    fun chooseForRecording(text: String, language: String?, previous: Choice?): Choice? {
        val all = renditions(text)
        val list = variants(text)
        val kept = previous?.variant?.let { old ->
            list.firstOrNull { it.bandwidth == old.bandwidth && it.height == old.height && it.audioGroup == old.audioGroup }
        }
        val variant = kept ?: run {
            val (muxed, separate) = list.partition { separateSounds(it, all).isEmpty() }
            val own = best(muxed, null)
            val other = best(separate, null)
            if (own != null && (other == null || !isLower(own, other))) own else other
        } ?: return null
        val sounds = separateSounds(variant, all)
        val old = previous?.sound?.takeIf { kept != null }
        val sound = sounds.firstOrNull { old != null && it.group == old.group && it.name == old.name && it.language == old.language }
            ?: language?.let(::threeLetter)?.let { wanted ->
                sounds.firstOrNull { it.language?.let(::threeLetter) == wanted }
            }
            ?: sounds.firstOrNull { it.default }
            ?: sounds.firstOrNull()
        return Choice(variant, sound)
    }

    /** "de", "de-AT", "deu" and "ger" are one language; the setting is stored as "deu". */
    private fun threeLetter(tag: String): String? {
        val code = tag.substringBefore('-').trim().lowercase(Locale.ROOT)
        return TrackLanguages.BIBLIOGRAPHIC_TO_TERMINOLOGY[code] ?: TrackLanguages.fromIso6391(code)
    }

    private fun best(from: List<Variant>, maxHeight: Int?): Variant? {
        val within = if (maxHeight == null) from else from.filter { (it.height ?: 0) <= maxHeight }
        return within.maxByOrNull { it.bandwidth } ?: from.minByOrNull { it.bandwidth }
    }

    /** By picture size when both state one; a sound-only variant states none and loses on its bandwidth. */
    private fun isLower(a: Variant, b: Variant): Boolean =
        if (a.height != null && b.height != null) a.height < b.height else a.bandwidth < b.bandwidth

    /** `KEY=VALUE,KEY="VALUE"` — quoted values may hold commas. */
    fun attribute(attributes: String, name: String): String? {
        var quoted = false
        val current = StringBuilder()
        val parts = mutableListOf<String>()
        attributes.forEach { c ->
            when {
                c == '"' -> { quoted = !quoted; current.append(c) }
                c == ',' && !quoted -> { parts += current.toString(); current.clear() }
                else -> current.append(c)
            }
        }
        parts += current.toString()
        return parts.firstNotNullOfOrNull { part ->
            val key = part.substringBefore('=').trim()
            if (key.equals(name, ignoreCase = true) && part.contains('=')) part.substringAfter('=').trim().trim('"') else null
        }
    }
}
