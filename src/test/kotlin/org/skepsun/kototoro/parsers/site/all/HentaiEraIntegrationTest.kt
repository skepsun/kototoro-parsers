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
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder

@EnabledIfEnvironmentVariable(named = "HENTAIERA_INTEGRATION_TEST", matches = "1")
class HentaiEraIntegrationTest {

    private val context = ContentLoaderContextMock
    private val parser = HentaiEra(context)

    @Test
    fun `live list search detail and image access`() = runBlocking {
        val latest = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter())
        assertTrue(latest.isNotEmpty(), "Expected a non-empty latest listing")
        val first = latest.first()
        assertTrue(first.title.isNotBlank(), "Listing title should not be blank")
        assertTrue(first.url.startsWith("/gallery/"), "Unexpected gallery url: ${first.url}")
        assertTrue(
            first.publicUrl.startsWith("https://hentaiera.com/gallery/"),
            "Unexpected public url: ${first.publicUrl}",
        )
        assertTrue(!first.coverUrl.isNullOrBlank(), "Listing cover should be present")

        val secondPage = parser.getListPage(2, SortOrder.NEWEST, ContentListFilter())
        assertTrue(secondPage.isNotEmpty(), "Expected a non-empty second listing page")
        assertTrue(
            parser.getListPage(100000, SortOrder.NEWEST, ContentListFilter()).isEmpty(),
            "Out-of-range page should be empty",
        )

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

        for (order in listOf(SortOrder.POPULARITY, SortOrder.RATING)) {
            val sorted = parser.getListPage(1, order, ContentListFilter())
            assertTrue(sorted.isNotEmpty(), "Expected non-empty listing for $order")
            assertTrue(
                sorted.all { it.publicUrl.startsWith("https://hentaiera.com/gallery/") },
                "Unexpected public urls for $order: ${sorted.map { it.publicUrl }}",
            )
        }

        val tag = ContentTag("futanari", "futanari", ContentParserSource.HENTAIERA)
        for (order in listOf(SortOrder.NEWEST, SortOrder.POPULARITY)) {
            val tagged = parser.getListPage(1, order, ContentListFilter(tags = setOf(tag)))
            assertTrue(tagged.isNotEmpty(), "Expected results for a tag route with $order")
            assertTrue(
                tagged.all {
                    it.url.startsWith("/gallery/") &&
                        it.publicUrl.startsWith("https://hentaiera.com/gallery/")
                },
                "Unexpected gallery urls on tag route: ${tagged.map { it.url }}",
            )
        }

        val details = parser.getDetails(first)
        assertTrue(details.title.isNotBlank())
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertTrue(details.chapters?.isNotEmpty() == true, "Default gallery should have a chapter")
        val chapter = details.chapters!!.single()
        val pages = parser.getPages(chapter)
        assertTrue(pages.isNotEmpty(), "Expected gallery pages")

        for (page in listOf(pages.first(), pages.last())) {
            val headers = parser.getRequestHeaders().newBuilder().apply {
                page.headers?.forEach { (name, value) -> set(name, value) }
            }.build()
            val request = Request.Builder()
                .url(parser.getPageUrl(page))
                .headers(headers)
                .build()
            context.httpClient.newCall(request).execute().use { response ->
                assertEquals(200, response.code, "Image request failed for ${page.url}")
                val contentType = response.header("Content-Type").orEmpty()
                assertTrue(
                    contentType.startsWith("image/"),
                    "Unexpected content type $contentType for ${page.url}",
                )
                val body = response.body
                assertNotNull(body, "Missing response body for ${page.url}")
                assertTrue(body!!.bytes().isNotEmpty(), "Empty response body for ${page.url}")
            }
        }
    }
}
