package tv.own.owntv.core.stalker

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class StalkerClientTest {

    // ---- MAC canonicalization ----

    @Test
    fun mac_plainHexBecomesColonForm() {
        assertEquals("00:1A:79:AA:BB:CC", StalkerClient.canonicalizeMac("001a79aabbcc"))
    }

    @Test
    fun mac_acceptsSeparatorsAndCase() {
        assertEquals("00:1A:79:AA:BB:CC", StalkerClient.canonicalizeMac("00:1a:79:aa:bb:cc"))
        assertEquals("00:1A:79:AA:BB:CC", StalkerClient.canonicalizeMac("00-1A-79-AA-BB-CC"))
        assertEquals("00:1A:79:AA:BB:CC", StalkerClient.canonicalizeMac(" 00.1a.79.aa.bb.cc "))
    }

    /** Some panels issue "virtual" MACs with letters past F — those must be accepted, not rejected. */
    @Test
    fun mac_acceptsNonHexLetters() {
        assertEquals("00:1A:79:AA:BB:PQ", StalkerClient.canonicalizeMac("00:1a:79:aa:bb:pq"))
        assertEquals("ZZ:ZZ:ZZ:ZZ:ZZ:ZZ", StalkerClient.canonicalizeMac("zzzzzzzzzzzz"))
    }

    @Test
    fun mac_rejectsWrongLengthAndNonAlphanumeric()  {
        assertNull(StalkerClient.canonicalizeMac("001a79aabbc"))
        assertNull(StalkerClient.canonicalizeMac("001a79aabbccdd"))
        assertNull(StalkerClient.canonicalizeMac("001&79aabbcc"))
        assertNull(StalkerClient.canonicalizeMac(""))
    }

    // ---- portal URL normalization ----

    @Test
    fun portalRoot_stripsCPathAndSlashes() {
        assertEquals("http://host:8080", StalkerClient.portalRoot("http://host:8080/c/"))
        assertEquals("http://host:8080", StalkerClient.portalRoot("http://host:8080/c"))
        assertEquals("http://host:8080", StalkerClient.portalRoot("http://host:8080/"))
        assertEquals("http://host:8080", StalkerClient.portalRoot("http://host:8080"))
    }

    @Test
    fun apiCandidates_probeOrder() {
        assertEquals(
            listOf(
                "http://host:8080/portal.php",
                "http://host:8080/stalker_portal/server/load.php",
                "http://host:8080/server/load.php",
            ),
            StalkerClient.apiCandidates("http://host:8080/c/"),
        )
    }

    @Test
    fun apiCandidates_directPhpEndpointComesFirst() {
        val candidates = StalkerClient.apiCandidates("http://host:8080/portal.php")
        assertEquals("http://host:8080/portal.php", candidates.first())
        assertFalse(candidates.drop(1).contains("http://host:8080/portal.php"))
    }

    @Test
    fun isValidPortalUrl_basicCheck() {
        assertTrue(StalkerClient.isValidPortalUrl("http://host:8080/c/"))
        assertTrue(StalkerClient.isValidPortalUrl("https://portal.example.com"))
        assertFalse(StalkerClient.isValidPortalUrl("host:8080/c/"))
        assertFalse(StalkerClient.isValidPortalUrl(""))
    }

    @Test
    fun profileUrl_macOnlyKeepsLegacySecondStepOff() {
        assertEquals(
            "http://host/portal.php?type=stb&action=get_profile&hd=1&auth_second_step=0&JsHttpRequest=1-xml",
            StalkerClient.profileUrl("http://host/portal.php", StalkerDeviceIdentity()),
        )
    }

    @Test
    fun profileUrl_advancedIdentityIsEncodedAndEnablesSecondStep() {
        val url = StalkerClient.profileUrl(
            "http://host/portal.php",
            StalkerDeviceIdentity(
                serialNumber = "SN 12/34",
                deviceId = "device+one",
                deviceId2 = "device two",
                signature = "sig=&value",
            ),
        )
        assertTrue(url.contains("auth_second_step=1"))
        assertTrue(url.contains("sn=SN+12%2F34"))
        assertTrue(url.contains("device_id=device%2Bone"))
        assertTrue(url.contains("device_id2=device+two"))
        assertTrue(url.contains("signature=sig%3D%26value"))
    }

    /**
     * The bug this pins: confirmed against a real portal that `sn`/`device_id`/`device_id2` already
     * registered to the MAC are still rejected ("Device conflict - device_id mismatch") when
     * `stb_type` is missing — the portal correlates identity against the claimed hardware model, not
     * the MAC alone. `stb_type` only means anything alongside identity, so a MAC-only request must not
     * carry it even when a model is supplied.
     */
    @Test
    fun profileUrl_stbTypeAccompaniesDeviceIdentity() {
        val url = StalkerClient.profileUrl(
            "http://host/portal.php",
            StalkerDeviceIdentity(deviceId = "device_one"),
            stbType = "MAG270",
        )
        assertTrue(url.contains("stb_type=MAG270"))
    }

    @Test
    fun profileUrl_stbTypeOmittedWithoutDeviceIdentity() {
        val url = StalkerClient.profileUrl("http://host/portal.php", StalkerDeviceIdentity(), stbType = "MAG270")
        assertFalse(url.contains("stb_type"))
    }

    // ---- get_profile's "device conflict" rejection, which arrives as an ordinary 200 OK ----

    /**
     * The bug this pins: a device-identity mismatch is a 200 OK carrying `msg`/`block_msg` and no real
     * profile fields — not empty, so the "empty profile" check let it through as a working session.
     * The actual failure then only surfaced later, as a bare-text `Authorization failed.` on whatever
     * call ran next.
     */
    @Test
    fun deviceConflictMessage_detectsAMismatchWithNoRealProfileFields() {
        assertEquals(
            "Device conflict - device_id mismatch",
            StalkerClient.deviceConflictMessage(
                mapOf("status" to "1", "msg" to "Device conflict - device_id mismatch", "block_msg" to "Please contact your provider"),
            ),
        )
    }

    @Test
    fun deviceConflictMessage_fallsBackToBlockMsgWhenMsgIsAbsent() {
        assertEquals(
            "Please contact your provider",
            StalkerClient.deviceConflictMessage(mapOf("block_msg" to "Please contact your provider")),
        )
    }

    @Test
    fun deviceConflictMessage_nullForARealProfile() {
        assertNull(StalkerClient.deviceConflictMessage(mapOf("id" to "1439338", "status" to "0", "stb_type" to "MAG270")))
    }

    @Test
    fun deviceConflictMessage_blankMessagesAreNotAConflict() {
        assertNull(StalkerClient.deviceConflictMessage(mapOf("status" to "0", "msg" to "", "block_msg" to " ")))
    }

    // ---- get_profile: today's request first, stb_type only as a retry after a device conflict ----

    private val conflict = mapOf("status" to "1", "msg" to "Device conflict - device_id mismatch")
    private val realProfile = mapOf("id" to "1439338", "status" to "0")

    /** Runs [StalkerClient.resolveProfile] against [answers] in order; each request's `stb_type` lands in [sent]. */
    private fun resolve(identity: StalkerDeviceIdentity, sent: MutableList<String?>, vararg answers: Map<String, String>) = runBlocking {
        val queue = ArrayDeque(answers.toList())
        StalkerClient.resolveProfile(identity, userAgent = null) { stbType -> sent += stbType; queue.removeFirst() }
    }

    @Test
    fun getProfile_aBlankMsgProfilePassesInOneRequest() {
        val sent = mutableListOf<String?>()
        assertEquals("0", resolve(StalkerDeviceIdentity(deviceId = "dev"), sent, mapOf("status" to "0", "msg" to ""))["status"])
        assertEquals(listOf<String?>(null), sent)
    }

    @Test
    fun getProfile_aConflictIsRetriedOnceWithStbType() {
        val sent = mutableListOf<String?>()
        assertEquals("1439338", resolve(StalkerDeviceIdentity(deviceId = "dev"), sent, conflict, realProfile)["id"])
        assertEquals(listOf(null, "MAG200"), sent)
    }

    @Test
    fun getProfile_aConflictTwiceIsAnAuthFailure() {
        val sent = mutableListOf<String?>()
        val error = runCatching { resolve(StalkerDeviceIdentity(deviceId = "dev"), sent, conflict, conflict) }.exceptionOrNull()
        assertTrue(error is StalkerClient.StalkerAuthException)
        assertEquals("Device conflict - device_id mismatch", error?.message)
        assertEquals(2, sent.size)
    }

    @Test
    fun getProfile_aMacOnlySourceNeverSendsStbType() {
        val sent = mutableListOf<String?>()
        assertTrue(runCatching { resolve(StalkerDeviceIdentity(), sent, conflict) }.exceptionOrNull() is StalkerClient.StalkerAuthException)
        assertEquals(listOf<String?>(null), sent)
    }

    // ---- create_link cmd prefix stripping ----

    @Test
    fun stripCmdPrefix_removesKnownPrefixes() {
        assertEquals("http://real/play/index.m3u8?token=X", StalkerClient.stripCmdPrefix("ffmpeg http://real/play/index.m3u8?token=X"))
        assertEquals("http://real/1.ts", StalkerClient.stripCmdPrefix("auto http://real/1.ts"))
        assertEquals("http://real/1.ts", StalkerClient.stripCmdPrefix("ffrt2 http://real/1.ts"))
        assertEquals("http://real/1.ts", StalkerClient.stripCmdPrefix("ffrt3 http://real/1.ts"))
        assertEquals("http://real/1.ts", StalkerClient.stripCmdPrefix("ffrt http://real/1.ts"))
    }

    @Test
    fun stripCmdPrefix_leavesPlainUrls() {
        assertEquals("http://real/1.ts", StalkerClient.stripCmdPrefix("http://real/1.ts"))
        assertEquals("http://real/1.ts", StalkerClient.stripCmdPrefix("  http://real/1.ts  "))
    }

    // ---- play_token left out of the re-sync comparison ----

    @Test
    fun withoutPlayToken_twoCallsOfOneChannelCompareEqual() {
        val first = "ffmpeg http://host:80/play/live.php?mac=00:1A:79:00:00:01&stream=1745079&extension=ts&play_token=abc123"
        val second = "ffmpeg http://host:80/play/live.php?mac=00:1A:79:00:00:01&stream=1745079&extension=ts&play_token=zz9"
        assertEquals(StalkerClient.withoutPlayToken(first), StalkerClient.withoutPlayToken(second))
        assertEquals(
            "ffmpeg http://host:80/play/live.php?mac=00:1A:79:00:00:01&stream=1745079&extension=ts",
            StalkerClient.withoutPlayToken(first),
        )
    }

    @Test
    fun withoutPlayToken_keepsEverythingElse() {
        // Another channel, or a token in the middle, still compares by the remaining parameters.
        val a = StalkerClient.withoutPlayToken("http://h/play/live.php?play_token=x&stream=1&extension=ts")
        val b = StalkerClient.withoutPlayToken("http://h/play/live.php?play_token=y&stream=2&extension=ts")
        assertTrue(a != b)
        assertEquals("ffrt http://localhost/ch/12345_", StalkerClient.withoutPlayToken("ffrt http://localhost/ch/12345_"))
        assertEquals("http://h/a.ts?token=keep", StalkerClient.withoutPlayToken("http://h/a.ts?token=keep"))
    }

    @Test
    fun hasPlayToken_onlyForCmdsThatCarryOne() {
        assertTrue(StalkerClient.hasPlayToken("ffmpeg http://h/play/live.php?stream=1&play_token=abc"))
        assertTrue(!StalkerClient.hasPlayToken("ffrt http://localhost/ch/12345_"))
        assertTrue(!StalkerClient.hasPlayToken("http://h/a.ts?token=keep"))
    }

    // ---- direct-play URL detection (portals that embed the real URL in the cmd) ----

    @Test
    fun isDirectPlayUrl_realHostWithQueryOrExtension() {
        // The light-ott portal shape: a full play.php URL with stream/token already present.
        assertTrue(StalkerClient.isDirectPlayUrl("http://host:80/play/live.php?mac=00:1A:79:1C:F8:46&stream=1745079&extension=ts&play_token=abc"))
        assertTrue(StalkerClient.isDirectPlayUrl("http://host/live/1.ts"))
    }

    @Test
    fun isDirectPlayUrl_localhostPlaceholderNeedsCreateLink() {
        assertFalse(StalkerClient.isDirectPlayUrl("http://localhost/ch/12345_"))
        assertFalse(StalkerClient.isDirectPlayUrl("http://127.0.0.1/ch/12345_0"))
    }

    @Test
    fun isDirectPlayUrl_nonUrlIsFalse() {
        assertFalse(StalkerClient.isDirectPlayUrl("ffmpeg localhost/ch/1"))
        assertFalse(StalkerClient.isDirectPlayUrl(""))
    }

    // ---- which status means "logged out" and which means "slow down" ----

    @Test
    fun httpFailure_401IsAnAuthFailure() {
        val e = StalkerClient.httpFailure(401, "http://host/portal.php")
        assertTrue(e is StalkerClient.StalkerAuthException)
    }

    /**
     * The regression this phase exists for: portals answer 403 for "too many connections for this
     * MAC". Turning that into an auth failure made every one of them tear down a working session and
     * handshake again, which is the worst possible reply to being asked to slow down.
     */
    @Test
    fun httpFailure_403IsThrottleNotAuth() {
        val e = StalkerClient.httpFailure(403, "http://host/portal.php")
        assertFalse("403 must never re-handshake", e is StalkerClient.StalkerAuthException)
        assertEquals(403, (e as StalkerClient.StalkerHttpException).code)
    }

    @Test
    fun httpFailure_otherStatusesKeepTheirCode() {
        assertEquals(503, (StalkerClient.httpFailure(503, "u") as StalkerClient.StalkerHttpException).code)
        assertEquals(429, (StalkerClient.httpFailure(429, "u") as StalkerClient.StalkerHttpException).code)
    }

    // ---- reading the real device model back out of a preset User-Agent, for get_profile's stb_type ----

    /**
     * `X-User-Agent`'s `Model:` is a fixed "MAG250" regardless of the source's actual User-Agent — a
     * real portal was confirmed by curl to not care. `stb_type` on `get_profile` is a different story:
     * confirmed by curl that the real device model, not whatever `User-Agent` happens to claim, has to
     * go there alongside device identity (see [profileUrl_stbTypeAccompaniesDeviceIdentity]). [magModel]
     * reads that model back out of one of the MAG presets' `User-Agent` strings — each names its own
     * model — which is the only reliable source for it without a dedicated field.
     */
    @Test
    fun magModel_readsTheModelOutOfTheUserAgentString() {
        assertEquals("MAG200", StalkerClient.magModel(StalkerClient.DEFAULT_MAG_USER_AGENT))
        assertEquals(
            "MAG270",
            StalkerClient.magModel("Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) MAG270 stbapp ver: 4 rev: 250 Safari/533.3"),
        )
        assertEquals(
            "MAG254",
            StalkerClient.magModel("Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) MAG254 stbapp ver: 4 rev: 250 Safari/533.3"),
        )
    }

    @Test
    fun magModel_isCaseInsensitive() {
        assertEquals("MAG250", StalkerClient.magModel("...mag250 stbapp..."))
    }

    @Test
    fun magModel_fallsBackToTheDefaultForANonMagUserAgent() {
        assertEquals("MAG200", StalkerClient.magModel("Mozilla/5.0 (Windows NT 10.0; Win64; x64)"))
        assertEquals("MAG200", StalkerClient.magModel(""))
    }

    // ---- catch-up: which field says a channel has an archive, and in what unit ----

    /**
     * The bug this pins. `tv_archive` is **Xtream's** field name; Ministra sends `enable_tv_archive`
     * and `archive`. Reading only the Xtream name marked every portal channel as having no archive, so
     * catch-up never appeared on a Stalker portal — 427 of the test portal's 11 545 channels have one.
     */
    @Test
    fun archive_isReadFromTheFieldsMinistraActuallySends() {
        assertTrue(StalkerClient.hasArchive(mapOf("enable_tv_archive" to "1")))
        assertTrue(StalkerClient.hasArchive(mapOf("archive" to "1")))
        // …and a panel that does use the Xtream name is still understood.
        assertTrue(StalkerClient.hasArchive(mapOf("tv_archive" to "1")))
        assertTrue(StalkerClient.hasArchive(mapOf("enable_tv_archive" to "1", "archive" to "1", "tv_archive_duration" to "72")))
    }

    @Test
    fun archive_absentOrZeroMeansNoCatchUp() {
        assertFalse(StalkerClient.hasArchive(emptyMap()))
        assertFalse(StalkerClient.hasArchive(mapOf("enable_tv_archive" to "0", "archive" to "0")))
        assertFalse(StalkerClient.hasArchive(mapOf("archive" to "")))
        // A duration alone is not a claim that the archive is switched on.
        assertFalse(StalkerClient.hasArchive(mapOf("tv_archive_duration" to "72")))
    }

    /**
     * Ministra states the archive length in HOURS. The test portal reports exactly 24, 48, 72 and 168
     * — one, two, three and seven days. Stored raw it would have offered a 72-day archive on a
     * three-day one.
     */
    @Test
    fun archiveDuration_hoursBecomeDays() {
        assertEquals(1, StalkerClient.archiveDays("24"))
        assertEquals(2, StalkerClient.archiveDays("48"))
        assertEquals(3, StalkerClient.archiveDays("72"))
        assertEquals(7, StalkerClient.archiveDays("168"))
    }

    /** A panel reporting a small number plainly means days — nobody sells a seven-hour archive. */
    @Test
    fun archiveDuration_smallValuesAreTakenAsDays() {
        assertEquals(7, StalkerClient.archiveDays("7"))
        assertEquals(3, StalkerClient.archiveDays("3"))
    }

    @Test
    fun archiveDuration_missingOrJunkIsNone() {
        assertEquals(0, StalkerClient.archiveDays(null))
        assertEquals(0, StalkerClient.archiveDays(""))
        assertEquals(0, StalkerClient.archiveDays("0"))
        assertEquals(0, StalkerClient.archiveDays("-5"))
        assertEquals(0, StalkerClient.archiveDays("lots"))
    }

    // ---- film / episode file cmd ----

    /** A portal that lists the storage URL as the file's cmd: create_link only answers the file id. */
    @Test
    fun vodFileCmd_urlCmdBecomesFileIdPath() {
        val row = mapOf(
            "id" to "1276510", "video_id" to "194054", "protocol" to "custom", "tmp_link_type" to "flussonic",
            "is_file" to "true", "cmd" to "http://cdn.example:55034/abc/video.m3u8",
        )
        assertEquals("/media/file_1276510.mpg", StalkerClient.vodFileCmd(row, "194054"))
    }

    /** A film's file row marked only by its video_id, as a MAG box sees it. */
    @Test
    fun vodFileCmd_rowOfThisFilmByVideoId() {
        val row = mapOf("id" to "2864686", "video_id" to "340945", "protocol" to "custom", "cmd" to "http://cdn.example/x/video.m3u8")
        assertEquals("/media/file_2864686.mpg", StalkerClient.vodFileCmd(row, "340945"))
    }

    @Test
    fun vodFileCmd_keepsMediaPathCmd() {
        assertEquals("/media/file_998882.mpg", StalkerClient.vodFileCmd(mapOf("id" to "998882", "cmd" to "/media/file_998882.mpg"), "45258"))
        assertEquals("ffmpeg /media/7.mpg", StalkerClient.vodFileCmd(mapOf("id" to "9", "is_file" to "1", "cmd" to "ffmpeg /media/7.mpg"), "45258"))
    }

    @Test
    fun vodFileCmd_fileWithoutCmdUsesItsId() {
        assertEquals("/media/file_42.mpg", StalkerClient.vodFileCmd(mapOf("id" to "42", "is_file" to "true"), "7"))
    }

    /** Another title's file is never linked, whatever else the row says. */
    @Test
    fun vodFileCmd_rowOfAnotherTitleIsNull() {
        val row = mapOf("id" to "2864686", "video_id" to "111", "is_file" to "true", "cmd" to "/media/file_2864686.mpg")
        assertNull(StalkerClient.vodFileCmd(row, "340945"))
    }

    /** An Xtream-backed portal ignores movie_id and lists catalogue titles: id and cmd, no file marks. */
    @Test
    fun vodFileCmd_catalogueTitleIsNull() {
        val row = mapOf("id" to "2193224", "name" to "Another film (2026)", "cmd" to "eyJ0eXBlIjoibW92aWUiLCJzdHJlYW1faWQiOiIyMTkzMjI0In0=")
        assertNull(StalkerClient.vodFileCmd(row, "2181106"))
    }

    /** Season and episode rows have an id but are not files: nothing to link. */
    @Test
    fun vodFileCmd_seasonOrEpisodeRowIsNull() {
        assertNull(StalkerClient.vodFileCmd(mapOf("id" to "50212", "is_season" to "true"), "1"))
        assertNull(StalkerClient.vodFileCmd(mapOf("id" to "1134113", "is_episode" to "true"), "1"))
        assertNull(StalkerClient.vodFileCmd(emptyMap(), "1"))
    }

    // ---- the file lookup as the portal answers it ----

    /** A client whose every request is answered with [body]. */
    private fun clientAnswering(body: String) = StalkerClient(
        okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            okhttp3.Response.Builder()
                .request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build(),
    )

    private fun lookup(body: String, movieId: String) = runBlocking {
        clientAnswering(body).getVodEpisodeFileCmd("http://portal/portal.php", "00:1A:79:AA:BB:CC", "t", null, movieId, "0", "0")
    }

    @Test
    fun fileLookup_portalListingOtherTitlesFindsNoFile() {
        val body = """{"js":{"total_items":2,"max_page_items":14,"data":[
            {"id":"2193224","name":"Another film","cmd":"eyJhIjoxfQ==","video_id":null,"is_file":null},
            {"id":"2193557","name":"A third film","cmd":"eyJiIjoyfQ=="}]}}"""
        assertEquals(StalkerClient.VodFileLookup(null, listsOtherTitles = true), lookup(body, "2181106"))
    }

    @Test
    fun fileLookup_filmWithAFileLinksIt() {
        val body = """{"js":{"total_items":1,"max_page_items":14,"data":[
            {"id":"2864686","video_id":"340945","protocol":"custom","tmp_link_type":"flussonic","cmd":"http://cdn/x/video.m3u8"}]}}"""
        assertEquals(StalkerClient.VodFileLookup("/media/file_2864686.mpg"), lookup(body, "340945"))
    }

    @Test
    fun fileLookup_emptyListIsNotOtherTitles() {
        val body = """{"js":{"total_items":0,"max_page_items":14,"data":[]}}"""
        assertEquals(StalkerClient.VodFileLookup(null, listsOtherTitles = false), lookup(body, "340945"))
    }

    // ---- a portal address that redirects ----

    /** Asks a portal at http://front whose bare address is answered by [root]; returns the result and every URL asked. */
    private fun handshakeAt(frontAnswers: Boolean, root: (okhttp3.Response.Builder) -> okhttp3.Response.Builder): Pair<Result<StalkerClient.Handshake>, List<String>> {
        val asked = mutableListOf<String>()
        val client = StalkerClient(
            okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
                val url = chain.request().url
                asked += url.newBuilder().query(null).build().toString()
                val answer = okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                when {
                    url.encodedPath == "/" -> root(answer.message("root").body("".toResponseBody())).build()
                    url.host == "front" && !frontAnswers -> throw java.net.UnknownHostException("backportal.php")
                    else -> answer.code(200).message("OK")
                        .body("""{"js":{"token":"abc"}}""".toResponseBody("application/json".toMediaType())).build()
                }
            }.build(),
        )
        return runBlocking { runCatching { client.resolveHandshake("http://front/c/", "00:1A:79:AA:BB:CC") } } to asked
    }

    @Test
    fun handshake_brokenRedirectIsFollowedFromTheBareAddress() {
        val (result, asked) = handshakeAt(frontAnswers = false) { it.code(301).header("Location", "http://back") }
        assertEquals(StalkerClient.Handshake("http://back/portal.php", "abc"), result.getOrThrow())
        assertEquals(1, asked.count { it == "http://front/" })
    }

    @Test
    fun handshake_aPortalThatAnswersGetsNoExtraRequest() {
        val (result, asked) = handshakeAt(frontAnswers = true) { it.code(301).header("Location", "http://back") }
        assertEquals("http://front/portal.php", result.getOrThrow().apiBase)
        assertEquals(listOf("http://front/portal.php"), asked)
    }

    @Test
    fun handshake_withoutARedirectTheFirstErrorStays() {
        val answers: List<(okhttp3.Response.Builder) -> okhttp3.Response.Builder> = listOf(
            { it.code(200) },
            { it.code(301).header("Location", "http://front/c/") }, // back to itself
        )
        answers.forEach { root ->
            val (result, asked) = handshakeAt(frontAnswers = false, root)
            assertTrue(result.exceptionOrNull() is java.net.UnknownHostException)
            assertEquals(4, asked.size)
        }
    }
}
