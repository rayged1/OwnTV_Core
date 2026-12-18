package tv.own.owntv.core.download

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.download.DownloadServer.Companion.moveLanded

class WebDavMoveTest {
    @Test
    fun `the partial gone and the free name holding the size sent is the upload, finished`() {
        assertTrue(moveLanded(partialSize = null, finalSize = 1_000L, length = 1_000L))
    }

    @Test
    fun `a partial still there means the move was not made`() {
        assertFalse(moveLanded(partialSize = 1_000L, finalSize = null, length = 1_000L))
        assertFalse(moveLanded(partialSize = 1_000L, finalSize = 1_000L, length = 1_000L))
    }

    @Test
    fun `nothing at the name means the move was not made`() {
        assertFalse(moveLanded(partialSize = null, finalSize = null, length = 1_000L))
    }

    @Test
    fun `a file of another size at the name is someone else's and is never taken for this upload`() {
        assertFalse(moveLanded(partialSize = null, finalSize = 999L, length = 1_000L))
        assertFalse(moveLanded(partialSize = null, finalSize = -1L, length = 1_000L))
    }

    @Test
    fun `with no size to compare, the vanished partial and the filled name are enough`() {
        assertTrue(moveLanded(partialSize = null, finalSize = 1_000L, length = null))
    }
}
