package org.skepsun.kototoro.parsers.site.en

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.model.ContentChapter

class HentaiPlayTest {

    private val parser = HentaiPlay(
        OfflineContentLoaderContext(
            mapOf("https://hentaiplay.net/test-episode-1-english/" to "hentaiplay/detail_with_empty_server_buttons.html"),
        ),
    )

    @Test
    fun `empty server buttons fall back to video source`() = runBlocking {
        val chapter = ContentChapter(
            id = 1L,
            url = "/test-episode-1-english/",
            title = "Episode 1",
            number = 1f,
            volume = 0,
            uploadDate = 0L,
            branch = null,
            scanlator = null,
            source = parser.source,
        )

        val pages = parser.getPages(chapter)
        assertEquals(listOf("https://hentaiplanet.info/Test-Episode-1.mp4"), pages.map { it.url })
    }
}
