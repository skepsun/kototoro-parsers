package org.skepsun.kototoro.parsers.site.en

import kotlinx.coroutines.runBlocking
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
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
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.exception.CloudFlareProtectedException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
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
    fun `passed forum page is never a challenge even when it mentions DDoS-Guard`() {
        val page = Jsoup.parse(
            """<html data-template="thread_view"><head><title>DDoS-Guard bypass talk | SimpCity</title>
               <script src="/.well-known/ddos-guard/check?context=free_splash"></script></head>
               <body><div class="p-body">thread body</div></body></html>""",
            "https://simpcity.cr/",
        )
        assertFalse(parser.isDDoSGuardChallenge(200, "ddos-guard", page))
        assertFalse(parser.isDDoSGuardChallenge(403, "ddos-guard", page))
    }

    @Test
    fun `logged-in thread without media fails plainly instead of asking for browser verification`() {
        val threadUrl = "https://simpcity.cr/threads/example-text.12345/"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(threadUrl to "simpcity/text-thread.html"),
            cookieJar = loggedInCookies,
        )
        assertThrows(ParseException::class.java) {
            runBlocking { Simpcity(context).getPages(chapter("/threads/example-text.12345/")) }
        }
        assertTrue(context.browserActions.isEmpty())
    }

    @Test
    fun `guest thread without media asks for login instead of browser verification`() {
        val threadUrl = "https://simpcity.cr/threads/example-text.12345/"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(threadUrl to "simpcity/text-thread.html"),
        )
        assertThrows(AuthRequiredException::class.java) {
            runBlocking { Simpcity(context).getPages(chapter("/threads/example-text.12345/")) }
        }
        assertTrue(context.browserActions.isEmpty())
    }

    @Test
    fun `403 challenge on list load triggers host browser verification`() {
        val url = "https://simpcity.cr/whats-new/posts/"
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
        val url = "https://simpcity.cr/whats-new/posts/"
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
        val url = "https://simpcity.cr/whats-new/posts/"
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
        val url = "https://simpcity.cr/whats-new/posts/"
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
    fun `Bunkr video chapter resolves to a signed direct link`() {
        val threadUrl = "https://simpcity.cr/threads/example-video.12345/"
        val bunkrPage = "https://bunkr.cr/f/example"
        val fixtures = mutableMapOf(
            threadUrl to "simpcity/video-thread.html",
            "https://glb-apisign.cdn.cr/sign?path=%2Fstorage%2Fmedia%2Fexample-video.mp4" to
                "simpcity/bunkr-sign.json",
        )
        listOf("/f/", "/v/", "/d/", "/embed/").forEach { path ->
            fixtures[bunkrPage.replace("/f/", path)] = "simpcity/bunkr-file.html"
        }
        val context = OfflineContentLoaderContext(
            fixtures,
            responseCodes = mapOf(bunkrPage.replace("/f/", "/embed/") to 404),
        )
        val parser = SimpcityVideo(context)
        val content = Content(
            id = 1L,
            title = "Example Video Thread",
            altTitles = emptySet(),
            url = "/threads/example-video.12345/",
            publicUrl = threadUrl,
            rating = RATING_UNKNOWN,
            contentRating = null,
            coverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = ContentParserSource.SIMPCITY_VIDEO,
        )
        val details = runBlocking { parser.getDetails(content) }
        val chapter = details.chapters.orEmpty().single()
        assertTrue(chapter.url.endsWith("|$bunkrPage"))

        val pages = runBlocking { parser.getPages(chapter) }
        assertEquals(1, pages.size)
        assertEquals(
            "https://c1fr-b.cdn.cr/storage/media/example-video.mp4?token=test-token&ex=1797591838",
            pages.single().url,
        )
        assertTrue(context.requests.any { it.contains("glb-apisign.cdn.cr/sign") })
        assertTrue(context.requests.none { it.contains("get.bunkrr.su") })
    }

    @Test
    fun `Bunkr file id fallback resolves through the media API before signing`() {
        val bunkrPage = "https://bunkr.cr/f/example"
        val fixtures = mutableMapOf(
            "https://dl.bunkr.cr/api/_001_v2" to "simpcity/bunkr-api.json",
            "https://glb-apisign.cdn.cr/sign?path=%2Fstorage%2Fmedia%2Fexample-video.mp4" to
                "simpcity/bunkr-sign.json",
        )
        listOf("/f/", "/v/", "/d/", "/embed/").forEach { path ->
            fixtures[bunkrPage.replace("/f/", path)] = "simpcity/bunkr-file-id.html"
        }
        val context = OfflineContentLoaderContext(fixtures)
        val chapter = ContentChapter(
            id = 1L,
            title = "Video 1",
            number = 1f,
            volume = 0,
            url = "video_url:/threads/example-video.12345/|$bunkrPage",
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = ContentParserSource.SIMPCITY_VIDEO,
        )
        val pages = runBlocking { SimpcityVideo(context).getPages(chapter) }
        assertEquals(1, pages.size)
        assertEquals(
            "https://c2ab-b.cdn.cr/storage/media/example-video.mp4?token=test-token&ex=1797591838",
            pages.single().url,
        )
        assertEquals(1, context.requests.count { it == "https://dl.bunkr.cr/api/_001_v2" })
    }

    @Test
    fun `direct Bunkr CDN link is still signed before playback`() {
        val cdnUrl = "https://c1fr-b.cdn.cr/storage/media/example-video.mp4"
        val context = OfflineContentLoaderContext(
            mapOf(
                "https://glb-apisign.cdn.cr/sign?path=%2Fstorage%2Fmedia%2Fexample-video.mp4" to
                    "simpcity/bunkr-sign.json",
            ),
        )
        val chapter = ContentChapter(
            id = 1L,
            title = "Video 1",
            number = 1f,
            volume = 0,
            url = "video_url:/threads/example-video.12345/|$cdnUrl",
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = ContentParserSource.SIMPCITY_VIDEO,
        )
        val pages = runBlocking { SimpcityVideo(context).getPages(chapter) }
        assertEquals(
            "$cdnUrl?token=test-token&ex=1797591838",
            pages.single().url,
        )
    }

    @Test
    fun `legacy Turbo host uses turbo cr sign API and decodes escaped query separators`() {
        val page = "https://turbovid.cr/d/E-26dWKftfB"
        val context = OfflineContentLoaderContext(
            mapOf(
                page to "simpcity/turbo-embed.html",
                "https://turbo.cr/api/sign?v=E-26dWKftfB" to "simpcity/turbo-sign.json",
            ),
        )
        val chapter = ContentChapter(
            id = 1L,
            title = "Video 1",
            number = 1f,
            volume = 0,
            url = "video_url:/threads/example-video.12345/|$page",
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = ContentParserSource.SIMPCITY_VIDEO,
        )
        val pages = runBlocking { SimpcityVideo(context).getPages(chapter) }
        assertEquals(
            "https://dl100.turbocdn.st/turbo/data/E-26dWKftfB.mp4?exp=1797592475&token=abc&fn=Example+Video.mp4",
            pages.single().url,
        )
    }

    @Test
    fun `Cyberdrop file resolves through auth API with the CDN referer`() {
        val page = "https://cyberdrop.cr/f/abc123"
        val context = OfflineContentLoaderContext(
            mapOf(
                "https://api.cyberdrop.cr/api/file/auth/abc123" to "simpcity/cyberdrop-auth.json",
            ),
        )
        val chapter = ContentChapter(
            id = 1L,
            title = "Video 1",
            number = 1f,
            volume = 0,
            url = "video_url:/threads/example-video.12345/|$page",
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = ContentParserSource.SIMPCITY_VIDEO,
        )
        val pages = runBlocking { SimpcityVideo(context).getPages(chapter) }
        assertEquals(
            "https://k1-cd.cdn.gigachad-cdn.ru/api/file/d/abc123?token=signed-token",
            pages.single().url,
        )
        assertEquals("https://cyberdrop.cr/", pages.single().headers?.get("Referer"))
    }

    @Test
    fun `Cyberdrop album requests nojs page and resolves its file links`() {
        val albumUrl = "https://cyberdrop.cr/a/album123"
        val context = OfflineContentLoaderContext(
            mapOf(
                "$albumUrl?nojs" to "simpcity/cyberdrop-album.html",
                "https://api.cyberdrop.cr/api/file/auth/abc123" to "simpcity/cyberdrop-auth.json",
            ),
        )
        val chapter = ContentChapter(
            id = 1L,
            title = "Video 1",
            number = 1f,
            volume = 0,
            url = "video_url:/threads/example-video.12345/|$albumUrl",
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = ContentParserSource.SIMPCITY_VIDEO,
        )
        val pages = runBlocking { SimpcityVideo(context).getPages(chapter) }
        assertEquals(
            listOf("https://k1-cd.cdn.gigachad-cdn.ru/api/file/d/abc123?token=signed-token"),
            pages.map { it.url },
        )
        assertTrue(context.requests.contains("$albumUrl?nojs"))
    }

    @Test
    fun `non-challenge 403 stays an HTTP error without opening browser`() {
        val url = "https://simpcity.cr/whats-new/posts/"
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
        val url = "https://simpcity.cr/whats-new/posts/"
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

    @Test
    fun `updated sort loads the 20-row New Posts list instead of the 6-row What's New landing page`() {
        val url = "https://simpcity.cr/whats-new/posts/"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(url to "simpcity/whats-new-posts-page1.html"),
        )
        val list = runBlocking {
            Simpcity(context).getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)
        }
        assertEquals(20, list.size)
        assertEquals("Whats New Thread 1001", list.first().title)
        assertEquals("Whats New Thread 1020", list.last().title)
        assertEquals(listOf(url), context.requests)
    }

    @Test
    fun `New Posts pagination keeps the search id from the first page`() {
        val firstPage = "https://simpcity.cr/whats-new/posts/"
        val secondPage = "https://simpcity.cr/whats-new/posts/147034495/page-2"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                firstPage to "simpcity/whats-new-posts-page1.html",
                secondPage to "simpcity/whats-new-posts-page2.html",
            ),
        )
        val parser = Simpcity(context)
        val page1 = runBlocking { parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY) }
        val page2 = runBlocking { parser.getListPage(2, SortOrder.UPDATED, ContentListFilter.EMPTY) }
        assertEquals(20, page1.size)
        assertEquals("Whats New Thread 1021", page2.first().title)
        assertEquals(listOf(firstPage, secondPage), context.requests)
    }

    @Test
    fun `New Posts page 2 resolves the search id when requested directly`() {
        val firstPage = "https://simpcity.cr/whats-new/posts/"
        val secondPage = "https://simpcity.cr/whats-new/posts/147034495/page-2"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                firstPage to "simpcity/whats-new-posts-page1.html",
                secondPage to "simpcity/whats-new-posts-page2.html",
            ),
        )
        val list = runBlocking {
            Simpcity(context).getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertEquals(20, list.size)
        assertEquals("Whats New Thread 1021", list.first().title)
        assertEquals(listOf(firstPage, secondPage), context.requests)
    }

    private val loggedInCookies = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
        override fun loadForRequest(url: HttpUrl): List<Cookie> = listOf(
            Cookie.Builder().domain(url.host).name("xf_user").value("1%2Ctoken").build(),
        )
    }

    private fun chapter(url: String) = ContentChapter(
        id = 1L,
        title = "Thread",
        number = 1f,
        volume = 0,
        url = url,
        scanlator = null,
        uploadDate = 0L,
        branch = null,
        source = ContentParserSource.SIMPCITY,
    )
}
