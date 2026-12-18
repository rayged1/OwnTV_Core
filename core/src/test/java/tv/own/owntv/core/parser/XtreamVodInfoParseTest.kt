package tv.own.owntv.core.parser

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test
import tv.own.owntv.core.network.HttpClient

/** `get_vod_info` bodies as panels send them. Runs on the real reader (see the test-only android.util.JsonReader). */
class XtreamVodInfoParseTest {

    private val client = XtreamClient(HttpClient(OkHttpClient()))

    private fun parse(json: String) = client.readVodInfo(json.byteInputStream())

    @Test
    fun `a full info block gives the plot, year, rating, length and pictures`() {
        val info = parse(
            """{"info":{"name":"Dune","plot":"  A noble family becomes embroiled in a war.  ","releasedate":"2021-09-15",
               "rating":"7.8","duration_secs":9360,"duration":"02:36:00","backdrop_path":["","https://img/back.jpg"],
               "cover_big":"https://img/cover.jpg","movie_image":"https://img/poster.jpg","genre":"Sci-Fi"},
               "movie_data":{"stream_id":42,"container_extension":"mkv"}}""",
        )
        assertEquals(
            XtVodInfo("A noble family becomes embroiled in a war.", 2021, 7.8, 9360, "https://img/back.jpg", "https://img/poster.jpg"),
            info,
        )
    }

    @Test
    fun `description stands in for a blank plot, and a clock duration is read when seconds are missing`() {
        val info = parse("""{"info":{"plot":"","description":"From the description.","duration":"01:52:30","release_date":"15.09.1999"}}""")
        assertEquals("From the description.", info.plot)
        assertEquals(6750, info.durationSecs)
        assertEquals(1999, info.year)
    }

    @Test
    fun `a backdrop given as one address and a release date given as an object are both handled`() {
        val info = parse("""{"info":{"backdrop_path":"https://img/one.jpg","releasedate":{"date":"2020"},"rating":0}}""")
        assertEquals("https://img/one.jpg", info.backdropUrl)
        assertEquals(null, info.year)
        assertEquals(null, info.rating)
    }

    @Test
    fun `a panel that knows nothing sends an empty list, which is no details at all`() {
        assertEquals(XtVodInfo(), parse("""{"info":[],"movie_data":{"stream_id":42}}"""))
        assertEquals(XtVodInfo(), parse("""[]"""))
    }
}
