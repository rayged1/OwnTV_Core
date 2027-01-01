package tv.own.owntv.core.network

/**
 * The User-Agent a provider needs, as learned while playing its channels.
 *
 * The players learn that a panel refuses the default one, but they live in another module. The recorder
 * asks here instead, so a channel that plays is also one that records. Null means nothing was learned.
 */
object LearnedUserAgent {
    /** Assigned by the player module when it starts; waits for the lessons kept by earlier runs. */
    @Volatile
    var forUrl: suspend (url: String) -> String? = { null }
}
