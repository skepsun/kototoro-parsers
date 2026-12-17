package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.util.await

@EnabledIfEnvironmentVariable(named = "NUDECOSPLAY_INTEGRATION_TEST", matches = "1")
internal class NudeCosplayIntegrationTest {

    private val parser = NudeCosplay(ContentLoaderContextMock)

    @Test
    fun `live list search details pages and images are accessible`() = runBlocking {
        val firstPage = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val secondPage = parser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertTrue(firstPage.isNotEmpty(), "NudeCosplay first list page is empty")
        assertTrue(secondPage.isNotEmpty(), "NudeCosplay second list page is empty")
        assertNotEquals(
            firstPage.map { it.url }.toSet(),
            secondPage.map { it.url }.toSet(),
            "NudeCosplay page 1 and page 2 returned the same content",
        )

        val first = firstPage.first()
        assertTrue(first.title.isNotBlank(), "NudeCosplay list item has blank title")
        assertTrue(first.url.isNotBlank(), "NudeCosplay list item has blank url")
        assertTrue(first.publicUrl.startsWith("https://"), "NudeCosplay publicUrl is not absolute")
        assertTrue(!first.coverUrl.isNullOrBlank(), "NudeCosplay list item has no cover")
        assertTrue(first.tags.isNotEmpty(), "NudeCosplay list item has no tags")

        val filterOptions = parser.getFilterOptions()
        assertTrue(filterOptions.availableTags.isNotEmpty(), "NudeCosplay filter options are empty")

        val searchTerm = Regex("[A-Za-z0-9]{3,}").find(first.title)?.value ?: "cosplay"
        val searchResults = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(query = searchTerm),
        )
        assertTrue(searchResults.isNotEmpty(), "NudeCosplay search returned no results: $searchTerm")

        for (query in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val garbage = parser.getListPage(
                1,
                SortOrder.NEWEST,
                ContentListFilter(query = query),
            )
            assertTrue(garbage.isEmpty(), "NudeCosplay garbage search should be empty: $query")
        }

        val popular = parser.getListPage(1, SortOrder.POPULARITY_WEEK, ContentListFilter.EMPTY)
        assertTrue(popular.isNotEmpty(), "NudeCosplay popular list is empty")

        val details = parser.getDetails(first)
        val chapters = details.chapters.orEmpty()
        assertEquals(1, chapters.size, "NudeCosplay detail should expose exactly one gallery chapter")
        assertTrue(!details.title.isBlank(), "NudeCosplay detail has blank title")
        assertTrue(!details.coverUrl.isNullOrBlank(), "NudeCosplay detail has no cover")

        val pages = parser.getPages(chapters.first())
        assertTrue(pages.isNotEmpty(), "NudeCosplay gallery pages are empty")
        assertTrue(pages.map { it.url }.toSet().size == pages.size, "NudeCosplay has duplicate pages")

        for (page in listOf(pages.first(), pages.last())) {
            val url = parser.getPageUrl(page)
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", parser.getRequestHeaders()["User-Agent"].orEmpty())
                .header("Referer", "https://${parser.domain}/")
                .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
                .header("Range", "bytes=0-1023")
                .get()
                .build()
            ContentLoaderContextMock.httpClient.newCall(request).await().use { response ->
                assertTrue(
                    response.code == 200 || response.code == 206,
                    "NudeCosplay image unavailable: HTTP ${response.code} ($url)",
                )
                val type = response.header("Content-Type").orEmpty()
                assertTrue(type.startsWith("image/"), "NudeCosplay response is not an image: $type ($url)")
            }
        }
    }
}
