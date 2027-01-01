package tv.own.owntv.core.backup

import java.net.URLDecoder
import java.net.URLEncoder
import tv.own.owntv.core.database.entity.SourceEntity

/** A provider account as an address carries it. */
internal data class AddressLogin(val username: String, val password: String)

/**
 * Takes the account out of a playlist's or a guide's address, for a backup made without a password.
 *
 * Every removed value becomes [MASK] in its own place, so the rest of the address stays readable, the
 * user can see what to fill in, and an Xtream-shaped one can be completed again ([fill]) as soon as the
 * playlist's login is known. An address whose secret cannot be told from an ordinary word is judged
 * carefully: asking for an address again costs a minute, a shared account costs the subscription.
 */
internal object AddressSecrets {
    const val MASK = "***"

    /** What a fetch of a masked address fails with; worded for the user by the sync-failure texts. */
    const val INCOMPLETE = "address_incomplete"

    private val userNames = setOf("username", "user", "u", "login")
    private val passNames = setOf("password", "pass", "pwd", "pw", "p")

    /** Query values that say what to send, never who asks. */
    private val harmless = setOf("type", "output", "format", "action", "lang", "language", "country", "region", "days", "ext", "compress")

    /** Path words an Xtream-style panel puts in front of `<user>/<password>`. */
    private val loginPaths = setOf("live", "movie", "series", "timeshift", "playlist", "get", "xmltv", "epg", "m3u", "m3u8")

    private val fileEnding = Regex("""\.(m3u8?|xml|gz|php|ts|mp4|mkv|txt|json|zip|xspf)$""", RegexOption.IGNORE_CASE)
    private val shortWord = Regex("[A-Za-z]{1,5}|[0-9]{1,3}")
    private val severalAddresses = Regex(",(?=\\s*https?://)", RegexOption.IGNORE_CASE)

    fun isMasked(address: String?): Boolean = address?.contains(MASK) == true

    /** The logins and MACs of [sources]: whatever address repeats one of them gives that account away. */
    fun knownIn(sources: Collection<SourceEntity>): Set<String> = sources.flatMap { s ->
        val inAddress = loginIn(s.url)
        listOf(s.username, s.password, s.mac, inAddress?.username, inAddress?.password)
    }.filterNotNull().filter { it.length >= MIN_KNOWN }.toSet()

    /** [address] with every account value replaced. A file, a folder or an address without any comes back unchanged. */
    fun mask(address: String, known: Set<String> = emptySet()): String =
        address.split(severalAddresses).joinToString(",") { maskOne(it, known) }

    private fun maskOne(address: String, known: Set<String>): String {
        val parts = split(address) ?: return address
        val userInfo = parts.userInfo?.let { if (':' in it) "$MASK:$MASK" else MASK }
        val login = loginAt(parts.path)
        val path = parts.path.mapIndexed { i, segment ->
            val ending = fileEnding.find(segment)?.value.orEmpty()
            val value = decode(segment.removeSuffix(ending))
            when {
                login != null && (i == login || i == login + 1) -> MASK
                value in known || isOpaque(value) -> MASK + ending
                else -> segment
            }
        }
        val query = parts.query?.split('&')?.joinToString("&") { pair ->
            val name = pair.substringBefore('=')
            val value = decode(pair.substringAfter('=', ""))
            when {
                '=' !in pair -> if (pair in known || isOpaque(decode(pair))) MASK else pair
                value.isEmpty() -> pair
                name.lowercase() in harmless && value !in known && !isOpaque(value) -> pair
                name.lowercase() !in userNames + passNames && value !in known && shortWord.matches(value) -> pair
                else -> "$name=$MASK"
            }
        }
        return Parts(parts.scheme, userInfo, parts.host, path, query, parts.fragment?.let { if (it.isEmpty()) it else MASK }).text()
    }

    /** The login [address] carries in its query (`username=`, `password=`) or its path (`/live/<user>/<password>/…`), if any. */
    fun loginIn(address: String): AddressLogin? {
        if (isMasked(address)) return null
        val parts = split(address) ?: return null
        val query = parts.query?.split('&').orEmpty().associate { it.substringBefore('=').lowercase() to decode(it.substringAfter('=', "")) }
        val user = userNames.firstNotNullOfOrNull { query[it]?.takeIf(String::isNotEmpty) }
        val pass = passNames.firstNotNullOfOrNull { query[it]?.takeIf(String::isNotEmpty) }
        if (user != null && pass != null) return AddressLogin(user, pass)
        return loginAt(parts.path)?.let { AddressLogin(decode(parts.path[it]), decode(parts.path[it + 1])) }
    }

    /** The login [source] is used with: its own fields, or for an M3U playlist its address. */
    fun loginOf(source: SourceEntity): AddressLogin? {
        val user = source.username
        val pass = source.password
        return if (!user.isNullOrBlank() && !pass.isNullOrBlank()) AddressLogin(user, pass) else loginIn(source.url)
    }

    /**
     * [masked] with [source]'s login put back, or null when it cannot be completed: the login is not known,
     * something other than a user name and a password was removed, or the address is on another server —
     * an account must never be sent to a host it does not belong to.
     */
    fun fill(masked: String, source: SourceEntity): String? {
        val login = loginOf(source) ?: return null
        val parts = split(masked) ?: return null
        if (!parts.sameServer(split(source.url) ?: return null)) return null
        val user = encode(login.username)
        val pass = encode(login.password)
        val gaps = parts.path.indices.filter { parts.path[it] == MASK }
        val path = if (gaps.size == 2 && gaps[1] == gaps[0] + 1) {
            parts.path.mapIndexed { i, s -> if (i == gaps[0]) user else if (i == gaps[1]) pass else s }
        } else parts.path
        val query = parts.query?.split('&')?.joinToString("&") { pair ->
            val name = pair.substringBefore('=')
            when {
                pair.substringAfter('=', "") != MASK -> pair
                name.lowercase() in userNames -> "$name=$user"
                name.lowercase() in passNames -> "$name=$pass"
                else -> pair
            }
        }
        return Parts(parts.scheme, parts.userInfo?.replace("$MASK:$MASK", "$user:$pass"), parts.host, path, query, parts.fragment)
            .text().takeIf { !isMasked(it) }
    }

    /** [fill] with the one playlist of [sources] it can be: two accounts on the same server leave it open. */
    fun fillFrom(masked: String, sources: Collection<SourceEntity>): String? =
        sources.mapNotNull { fill(masked, it) }.distinct().singleOrNull()

    private class Parts(
        val scheme: String,
        val userInfo: String?,
        val host: String,
        val path: List<String>,
        val query: String?,
        val fragment: String?,
    ) {
        fun sameServer(other: Parts): Boolean = host.substringBeforeLast(':').equals(other.host.substringBeforeLast(':'), ignoreCase = true)

        fun text(): String = scheme + (userInfo?.let { "$it@" } ?: "") + host + path.joinToString("/") +
            (query?.let { "?$it" } ?: "") + (fragment?.let { "#$it" } ?: "")
    }

    /** Null for anything but a network address: a path on the device holds no account. */
    private fun split(address: String): Parts? {
        val start = address.indexOf("://").takeIf { it > 0 } ?: return null
        val scheme = address.substring(0, start + 3)
        if (scheme.equals("file://", ignoreCase = true) || scheme.equals("content://", ignoreCase = true)) return null
        val rest = address.substring(start + 3)
        val beforeFragment = rest.substringBefore('#')
        val beforeQuery = beforeFragment.substringBefore('?')
        val authority = beforeQuery.substringBefore('/')
        return Parts(
            scheme = scheme,
            userInfo = authority.substringBeforeLast('@', "").takeIf { '@' in authority },
            host = authority.substringAfterLast('@'),
            path = beforeQuery.substring(authority.length).split('/'),
            query = beforeFragment.substringAfter('?', "").takeIf { '?' in beforeFragment },
            fragment = rest.substringAfter('#', "").takeIf { '#' in rest },
        )
    }

    /**
     * Where the user name of a `<user>/<password>` pair stands in [path] (whose first entry is the empty
     * text before the leading slash): behind one of [loginPaths], or in front of a stream number.
     */
    private fun loginAt(path: List<String>): Int? {
        fun pairAt(i: Int) = i + 1 < path.size && path[i].isNotEmpty() && path[i + 1].isNotEmpty() &&
            fileEnding.find(path[i]) == null && fileEnding.find(path[i + 1]) == null
        val marked = path.indexOfFirst { it.lowercase() in loginPaths }
        if (marked >= 0 && pairAt(marked + 1)) return marked + 1
        val bare = path.size == 4 && path[3].substringBefore('.').let { it.isNotEmpty() && it.all(Char::isDigit) }
        return if (bare && pairAt(1)) 1 else null
    }

    /** A made-up word (`a81f0c2e`, `AbC12xYz`) rather than one somebody chose to be read (`sports-2024`). */
    private fun isOpaque(value: String): Boolean = value.split('-', '_', '.', '~', ' ').any { piece ->
        val switches = piece.zipWithNext().count { (a, b) -> a.isDigit() != b.isDigit() }
        val caseSwitches = piece.zipWithNext().count { (a, b) -> a.isLowerCase() && b.isUpperCase() }
        (piece.length >= 6 && switches >= 2) || (piece.length >= 10 && (caseSwitches >= 3 || piece.all(Char::isDigit))) ||
            piece.length >= 24
    }

    private fun decode(text: String): String = runCatching { URLDecoder.decode(text, "UTF-8") }.getOrDefault(text)

    /** Valid in a path and in a query alike. */
    private fun encode(text: String): String = URLEncoder.encode(text, "UTF-8").replace("+", "%20")

    /** Shorter words turn up in addresses by chance. */
    private const val MIN_KNOWN = 4
}
