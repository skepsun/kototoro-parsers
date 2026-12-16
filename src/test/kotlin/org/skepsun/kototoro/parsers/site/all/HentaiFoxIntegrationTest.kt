package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder

@EnabledIfEnvironmentVariable(named = "HENTAIFOX_INTEGRATION_TEST", matches = "1")
class HentaiFoxIntegrationTest {

    private val context = ContentLoaderContextMock
    private val parser = HentaiFox(context)

    @Test
    fun `live list search detail and image access`() = runBlocking {
        val latest = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter())
        assertTrue(latest.isNotEmpty(), "Expected a non-empty latest listing")
        val first = latest.first()
        assertTrue(first.title.isNotBlank(), "Listing title should not be blank")
        assertTrue(first.url.startsWith("/gallery/"), "Unexpected gallery url: ${first.url}")
        assertTrue(first.publicUrl.startsWith("https://"), "Unexpected public url: ${first.publicUrl}")
        assertNotNull(first.coverUrl, "Listing cover should be present")

        assertTrue(
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "zzqxjvkwp")).isEmpty(),
            "Garbage search query should return an empty list",
        )
        assertTrue(
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "qwertyuiop987654")).isEmpty(),
            "Second garbage search query should return an empty list",
        )
        val search = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "silent saturn"))
        assertTrue(search.isNotEmpty(), "Expected results for a real title search")
        assertTrue(
            parser.getListPage(100000, SortOrder.NEWEST, ContentListFilter()).isEmpty(),
            "Out-of-range page should be empty",
        )
        val tag = ContentTag("futanari", "futanari", ContentParserSource.HENTAIFOX)
        val tagged = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(tag)))
        assertTrue(tagged.isNotEmpty(), "Expected results for a tag route")
        assertTrue(
            tagged.all { it.url.startsWith("/gallery/") && it.publicUrl.startsWith("https://hentaifox.com/gallery/") },
            "Unexpected gallery urls on tag route: ${tagged.map { it.url }}",
        )

        val details = parser.getDetails(first)
        assertTrue(details.title.isNotBlank())
        assertTrue(details.chapters?.isNotEmpty() == true, "Default gallery should have a chapter")
        val chapter = details.chapters!!.first()
        val pages = parser.getPages(chapter)
        assertTrue(pages.isNotEmpty(), "Expected gallery pages")

        for (page in listOf(pages.first(), pages.last())) {
            val request = Request.Builder()
                .url(page.url)
                .headers(parser.getRequestHeaders())
                .build()
            context.httpClient.newCall(request).execute().use { response ->
                assertEquals(200, response.code, "Image request failed for ${page.url}")
                val contentType = response.header("Content-Type").orEmpty()
                assertTrue(contentType.startsWith("image/"), "Unexpected content type $contentType for ${page.url}")
                assertNotNull(response.body, "Missing response body for ${page.url}")
            }
        }
    }
}
