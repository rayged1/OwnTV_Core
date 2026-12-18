package tv.own.owntv.core.metadata

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class TmdbProviderTest {

    @Test
    fun detailsUrl_appendsTranslationsOnlyForNonEnglishLanguage() {
        assertEquals(
            "https://worker.example/3/movie/101" +
                "?append_to_response=credits,external_ids,videos,images,translations" +
                "&include_image_language=ar,en,null" +
                "&include_video_language=ar,en,null" +
                "&language=ar",
            TmdbProvider.buildDetailsUrl(
                baseUrl = "https://worker.example/",
                apiKey = null,
                language = "ar",
                type = MetadataType.MOVIE,
                tmdbId = 101,
            ),
        )

        assertEquals(
            "https://api.themoviedb.org/3/tv/202" +
                "?append_to_response=credits,external_ids,videos,images,translations" +
                "&include_image_language=ar,en,null" +
                "&include_video_language=ar,en,null" +
                "&language=ar-SA" +
                "&api_key=a%2Bb",
            TmdbProvider.buildDetailsUrl(
                baseUrl = TmdbProvider.TMDB_DIRECT_BASE,
                apiKey = "a+b",
                language = "ar-SA",
                type = MetadataType.TV,
                tmdbId = 202,
            ),
        )

        assertEquals(
            "https://worker.example/3/movie/101" +
                "?append_to_response=credits,external_ids,videos,images" +
                "&include_image_language=en,null" +
                "&include_video_language=en,null" +
                "&language=en",
            TmdbProvider.buildDetailsUrl(
                baseUrl = "https://worker.example",
                apiKey = null,
                language = "en",
                type = MetadataType.MOVIE,
                tmdbId = 101,
            ),
        )

        assertEquals(
            "https://worker.example/3/movie/101" +
                "?append_to_response=credits,external_ids,videos,images" +
                "&include_image_language=en,null" +
                "&include_video_language=en,null" +
                "&language=en-US",
            TmdbProvider.buildDetailsUrl(
                baseUrl = "https://worker.example",
                apiKey = null,
                language = "en-US",
                type = MetadataType.MOVIE,
                tmdbId = 101,
            ),
        )

        assertEquals(
            "https://worker.example/3/tv/202" +
                "?append_to_response=credits,external_ids,videos,images" +
                "&include_image_language=en,null" +
                "&include_video_language=en,null",
            TmdbProvider.buildDetailsUrl(
                baseUrl = "https://worker.example",
                apiKey = null,
                language = "",
                type = MetadataType.TV,
                tmdbId = 202,
            ),
        )
    }

    @Test
    fun movieDetails_keepsLocalizedOverviewWhenPresent() {
        val body = detailsJson(
            id = 101,
            isTv = false,
            overview = "وصف عربي",
            translations = listOf(translationEntry("en", "US", "English US overview")),
        )

        val details = TmdbProvider.parseMovieDetails(body, "ar")
        assertNotNull(details)
        assertEquals("وصف عربي", details!!.overview)
    }

    @Test
    fun tvDetails_keepsLocalizedOverviewWhenPresent() {
        val body = detailsJson(
            id = 202,
            isTv = true,
            overview = "ملخص المسلسل بالعربية",
            translations = listOf(translationEntry("en", "US", "English US series overview")),
        )

        val details = TmdbProvider.parseTvDetails(body, "ar")
        assertNotNull(details)
        assertEquals("ملخص المسلسل بالعربية", details!!.overview)
    }

    @Test
    fun movieDetails_fallsBackToEnglishUsOverviewWhenLocalizedIsBlank() {
        val translations = listOf(
            translationEntry("fr", "FR", "Résumé français"),
            translationEntry("en", "GB", "English UK overview"),
            translationEntry("en", "US", "English US overview"),
        )

        for (blankOverview in listOf("", "   ", JSONObject.NULL)) {
            val body = detailsJson(
                id = 101,
                isTv = false,
                overview = blankOverview,
                translations = translations,
            )
            val details = TmdbProvider.parseMovieDetails(body, "ar")
            assertNotNull(details)
            assertEquals("English US overview", details!!.overview)
        }
    }

    @Test
    fun tvDetails_fallsBackToFirstNonBlankEnglishOverviewWhenUsMissingOrBlank() {
        val usBlankBody = detailsJson(
            id = 202,
            isTv = true,
            overview = "",
            translations = listOf(
                translationEntry("en", "US", "   "),
                translationEntry("en", "GB", "English UK overview"),
                translationEntry("en", "CA", "English CA overview"),
            ),
        )
        assertEquals("English UK overview", TmdbProvider.parseTvDetails(usBlankBody, "ar")!!.overview)

        val noUsBody = detailsJson(
            id = 203,
            isTv = true,
            overview = "",
            translations = listOf(
                translationEntry("en", "GB", ""),
                translationEntry("en", "CA", "English CA overview"),
            ),
        )
        assertEquals("English CA overview", TmdbProvider.parseTvDetails(noUsBody, "ar")!!.overview)
    }

    @Test
    fun details_missingTranslationsOrMissingEnglishReturnsNullGracefully() {
        val noTranslationsMovie = detailsJson(
            id = 101,
            isTv = false,
            overview = "",
            translations = null,
        )
        assertNull(TmdbProvider.parseMovieDetails(noTranslationsMovie, "ar")!!.overview)

        val noEnglishTv = detailsJson(
            id = 202,
            isTv = true,
            overview = "   ",
            translations = listOf(
                translationEntry("fr", "FR", "Résumé français"),
                JSONObject().put("iso_639_1", "en").put("iso_3166_1", "US"), // missing data object
                translationEntry("en", "GB", JSONObject.NULL),
            ),
        )
        assertNull(TmdbProvider.parseTvDetails(noEnglishTv, "ar")!!.overview)
    }

    private fun detailsJson(
        id: Int,
        isTv: Boolean,
        overview: Any?,
        translations: List<JSONObject>?,
    ): String {
        val root = JSONObject()
            .put("id", id)
            .put(if (isTv) "name" else "title", "Sample Title")
            .put(if (isTv) "first_air_date" else "release_date", "2024-01-15")
            .put("overview", overview)
        if (translations != null) {
            root.put(
                "translations",
                JSONObject().put("translations", JSONArray(translations)),
            )
        }
        return root.toString()
    }

    private fun translationEntry(lang: String, country: String, overview: Any?): JSONObject =
        JSONObject()
            .put("iso_639_1", lang)
            .put("iso_3166_1", country)
            .put("data", JSONObject().put("overview", overview))
}
