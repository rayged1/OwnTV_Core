package tv.own.owntv.player

/**
 * Is mpv's audio sink draining multichannel PCM too fast? The visible symptom is video running ahead
 * of the file's own frame rate, because mpv's clock follows the audio.
 *
 * The video rate is compared with what the file should give: mpv's software deinterlacer sends one
 * frame per field, so a 25 fps interlaced stream legitimately shows 50 fps once it runs. Counting that
 * as a runaway forced stereo and reloaded the programme on every 1080i channel that fell to software.
 */
internal object SurroundRunaway {
    /** How many times too fast the video runs, or null when it does not run away. */
    fun factor(containerFps: Double, measuredFps: Double, deinterlaced: Boolean): Double? {
        if (containerFps <= 1.0) return null // unknown on much live TS; a guess would be a false positive
        val expected = if (deinterlaced) containerFps * 2 else containerFps
        return (measuredFps / expected).takeIf { it > RUNAWAY_FACTOR }
    }

    private const val RUNAWAY_FACTOR = 1.5
}
