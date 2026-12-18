package org.skepsun.kototoro.parsers.site.en

import kotlinx.coroutines.runBlocking
import org.jsoup.HttpStatusException
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.Broken
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.exception.CloudFlareProtectedException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.SortOrder
import java.io.IOException

class SimpcityTest {

    private val parser = Simpcity(ContentLoaderContextMock)

    private class ParserInteractionRequiredException(
        val sourceName: String,
        val url: String,
    ) : Exception("Source $sourceName needs a browser action")

    private class InteractiveActionRequiredException(val url: String) : IOException("Interactive required")

    private fun fixture(name: String): Document = Jsoup.parse(
        javaClass.getResourceAsStream("/fixtures/simpcity/$name")?.bufferedReader()?.use { it.readText() }
            ?: error("missing fixture $name"),
        "https://simpcity.cr/",
    )

    @Test
    fun `detects real DDoS-Guard challenge page`() {
        val challenge = fixture("ddos-guard-challenge.html")
        assertTrue(parser.isDDoSGuardChallenge(403, "ddos-guard", challenge))
        // 状态码或 Server 头缺失时，仅凭挑战页正文也能识别
        assertTrue(parser.isDDoSGuardChallenge(200, null, challenge))
        assertFalse(parser.isDDoSGuardChallenge(200, "ddos-guard", fixture("normal-page.html")))
    }

    @Test
    fun `does not misclassify normal forum page or non-challenge 403`() {
        val normal = fixture("normal-page.html")
        // DDoS-Guard 也会给正常放行的页面加 server 头，不能只看头
        assertFalse(parser.isDDoSGuardChallenge(200, "ddos-guard", normal))
        // XenForo 自己的权限错误页有页面骨架，不能当挑战页
        assertFalse(parser.isDDoSGuardChallenge(403, "ddos-guard", normal))
        val mention = Jsoup.parse(
            """<html data-template="thread_view"><head><title>Thread | SimpCity</title></head>
               <body><div class="p-body">discussion about DDoS-Guard and check.ddos-guard.net</div></body></html>""",
            "https://simpcity.cr/",
        )
        assertFalse(parser.isDDoSGuardChallenge(200, "ddos-guard", mention))
    }

    @Test
    fun `403 challenge on list load triggers host browser verification`() {
        val url = "https://simpcity.cr/whats-new/"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(url to "simpcity/ddos-guard-challenge.html"),
            responseCodes = mapOf(url to 403),
        )
        val error = assertThrows(ParseException::class.java) {
            runBlocking { Simpcity(context).getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY) }
        }
        assertEquals(listOf(url), context.browserActions)
        assertEquals(listOf(url), context.requests)
        assertTrue(error.shortMessage.orEmpty().contains("DDoS-Guard"))
    }

    @Test
    fun `403 challenge on filter options triggers host browser verification`() {
        val url = "https://simpcity.cr/"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(url to "simpcity/ddos-guard-challenge.html"),
            responseCodes = mapOf(url to 403),
        )
        val error = assertThrows(ParseException::class.java) {
            runBlocking { Simpcity(context).getFilterOptions() }
        }
        assertEquals(listOf(url), context.browserActions)
        assertTrue(error.shortMessage.orEmpty().contains("DDoS-Guard"))
    }

    @Test
    fun `video source shares the same challenge verification flow`() {
        val url = "https://simpcity.cr/whats-new/"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(url to "simpcity/ddos-guard-challenge.html"),
            responseCodes = mapOf(url to 403),
        )
        assertThrows(ParseException::class.java) {
            runBlocking { SimpcityVideo(context).getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY) }
        }
        assertEquals(listOf(url), context.browserActions)
    }

    @Test
    fun `video source is enabled on Android`() {
        assertNull(SimpcityVideo::class.java.getAnnotation(Broken::class.java))
    }

    @Test
    fun `filter tags keep the source of each Simpcity parser`() {
        val home = "https://simpcity.cr/"
        val forum = "https://simpcity.cr/forums/onlyfans.8/"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                home to "simpcity/filter-home.html",
                forum to "simpcity/filter-forum.html",
            ),
        )
        val regular = runBlocking { Simpcity(context).getFilterOptions() }
        val video = runBlocking { SimpcityVideo(context).getFilterOptions() }
        assertTrue(regular.availableTags.isNotEmpty())
        assertTrue(regular.availableTags.all { it.source == ContentParserSource.SIMPCITY })
        assertTrue(video.availableTags.isNotEmpty())
        assertTrue(video.availableTags.all { it.source == ContentParserSource.SIMPCITY_VIDEO })
        assertEquals(regular.availableTags.map { it.key }, video.availableTags.map { it.key })
    }

    @Test
    fun `parser host interaction exception becomes a browser challenge with its cause preserved`() {
        val url = "https://simpcity.cr/whats-new/"
        val hostError = ParserInteractionRequiredException("SIMPCITY", url)
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(url to "simpcity/ddos-guard-challenge.html"),
            responseCodes = mapOf(url to 403),
        ).apply { browserActionError = { hostError } }
        val error = assertThrows(CloudFlareProtectedException::class.java) {
            runBlocking { Simpcity(context).getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY) }
        }
        assertEquals(url, error.url)
        assertSame(hostError, error.cause)
        assertTrue(error.javaClass.name.contains("CloudFlareProtected", ignoreCase = true))
        assertEquals(url, error.javaClass.getMethod("getUrl").invoke(error))
        assertEquals(listOf(url), context.browserActions)
    }

    @Test
    fun `Android interactive browser exception stays directly visible to the host`() {
        val url = "https://simpcity.cr/whats-new/"
        val hostError = InteractiveActionRequiredException(url)
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(url to "simpcity/ddos-guard-challenge.html"),
            responseCodes = mapOf(url to 403),
        ).apply { browserActionError = { hostError } }
        val error = assertThrows(InteractiveActionRequiredException::class.java) {
            runBlocking { Simpcity(context).getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY) }
        }
        assertSame(hostError, error)
        assertEquals(listOf(url), context.browserActions)
    }

    @Test
    fun `non-challenge 403 stays an HTTP error without opening browser`() {
        val url = "https://simpcity.cr/whats-new/"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(url to "simpcity/normal-page.html"),
            responseCodes = mapOf(url to 403),
        )
        assertThrows(HttpStatusException::class.java) {
            runBlocking { Simpcity(context).getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY) }
        }
        assertTrue(context.browserActions.isEmpty())
    }

    @Test
    fun `normal page is fetched and parsed after challenge guard`() {
        val url = "https://simpcity.cr/whats-new/"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(url to "simpcity/normal-page.html"),
        )
        val list = runBlocking {
            Simpcity(context).getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)
        }
        assertEquals(1, list.size)
        assertEquals("Example Thread", list[0].title)
        assertEquals("/threads/example-thread.12345/", list[0].url)
        assertEquals(listOf(url), context.requests)
        assertTrue(context.browserActions.isEmpty())
    }
}
