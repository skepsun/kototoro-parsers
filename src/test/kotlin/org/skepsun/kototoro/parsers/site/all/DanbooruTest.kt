package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import org.jsoup.HttpStatusException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.SourceConfigMock
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import java.time.OffsetDateTime

internal class DanbooruTest {

    private val defaultDomain = "danbooru.donmai.us"
    private val mirrorDomain = "safebooru.donmai.us"
    private val jsonType = "application/json; charset=utf-8"
    private val listUrl = "https://$defaultDomain/posts.json?page=1&limit=20&tags="
    private val detailUrl = "https://$defaultDomain/posts/9100001.json"

    private fun jsonContext(
        vararg urls: String,
        extraFixtures: Map<String, String> = emptyMap(),
        responseCodes: Map<String, Int> = emptyMap(),
        transformBody: (okhttp3.Request, String) -> String = { _, body -> body },
    ): OfflineContentLoaderContext {
        val fixtures = buildMap {
            for (url in urls) {
                val fixture = when {
                    url.contains("/posts/") && url.endsWith(".json") -> "danbooru/detail.json"
                    url.contains("empty") || url.contains("page=1000") -> "danbooru/empty.json"
                    url.contains("error") -> "danbooru/error.json"
                    else -> "danbooru/list.json"
                }
                put(url, fixture)
            }
            putAll(extraFixtures)
        }
        return OfflineContentLoaderContext(
            fixtures = fixtures,
            responseCodes = responseCodes,
            responseTypes = fixtures.keys.associateWith { jsonType },
            transformBody = transformBody,
        )
    }

    private fun seed(
        url: String = "posts/9100001",
        source: ContentParserSource = ContentParserSource.DANBOORU,
    ): Content = Content(
        id = 1L,
        title = "Old title",
        altTitles = emptySet(),
        url = url,
        publicUrl = "https://$defaultDomain/$url",
        rating = RATING_UNKNOWN,
        contentRating = null,
        coverUrl = null,
        tags = emptySet(),
        state = null,
        authors = emptySet(),
        source = source,
    )

    private fun chapter(
        url: String = "posts/9100001",
        source: ContentParserSource = ContentParserSource.DANBOORU,
    ): ContentChapter = ContentChapter(
        id = 1L,
        title = null,
        number = 1f,
        volume = 0,
        url = url,
        scanlator = null,
        uploadDate = 0L,
        branch = null,
        source = source,
    )

    private fun detailBody(
        ext: String,
        fileUrl: String?,
        largeFileUrl: String?,
        rating: String = "g",
        previewFileUrl: String? = null,
    ): String {
        fun quotedOrNull(value: String?) = value?.let { "\"$it\"" } ?: "null"
        return """{"id":9100001,"rating":"$rating","file_ext":"$ext",""" +
            """"file_url":${quotedOrNull(fileUrl)},""" +
            """"large_file_url":${quotedOrNull(largeFileUrl)},""" +
            """"preview_file_url":${quotedOrNull(previewFileUrl)}}"""
    }

    @Test
    fun `configuration capabilities filters and url building match site`() = runBlocking {
        val tagsUrl = "https://$defaultDomain/tags.json?search%5Border%5D=count&limit=50"
        val parserContext = jsonContext(
            tagsUrl,
            extraFixtures = mapOf(tagsUrl to "danbooru/tags.json"),
        )
        val parser = Danbooru(parserContext)

        assertEquals(defaultDomain, parser.domain)
        assertEquals(listOf(defaultDomain, mirrorDomain), parser.configKeyDomain.presetValues.toList())
        assertEquals(
            setOf(SortOrder.NEWEST, SortOrder.RATING, SortOrder.POPULARITY),
            parser.availableSortOrders,
        )
        assertEquals(SortOrder.NEWEST, parser.defaultSortOrder)
        assertTrue(parser.filterCapabilities.isMultipleTagsSupported)
        assertTrue(parser.filterCapabilities.isTagsExclusionSupported)
        assertTrue(parser.filterCapabilities.isSearchSupported)
        assertTrue(parser.filterCapabilities.isSearchWithFiltersSupported)
        assertFalse(parser.filterCapabilities.isYearSupported)
        assertFalse(parser.filterCapabilities.isYearRangeSupported)
        assertFalse(parser.filterCapabilities.isAuthorSearchSupported)
        assertFalse(parser.filterCapabilities.isOriginalLocaleSupported)

        val options = parser.getFilterOptions()
        assertEquals(
            setOf(ContentRating.SAFE, ContentRating.SUGGESTIVE, ContentRating.ADULT),
            options.availableContentRating,
        )
        assertEquals(setOf(ContentType.IMAGE_SET), options.availableContentTypes)
        assertEquals(listOf("1girl", "highres", "solo"), options.availableTags.map { it.key })
        assertEquals(listOf("1girl", "highres", "solo"), options.availableTags.map { it.title })
        assertTrue(options.availableTags.all { it.source == parser.source })
        assertEquals(listOf(tagsUrl), parserContext.requests)
        assertEquals(options.availableTags, parser.getFilterOptions().availableTags)
        assertEquals(listOf(tagsUrl), parserContext.requests)
        assertTrue(options.tagGroups.isEmpty())
        assertTrue(options.availableStates.isEmpty())
        assertTrue(options.availableDemographics.isEmpty())
        assertTrue(options.availableLocales.isEmpty())

        val configKeys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(configKeys)
        assertTrue(configKeys.contains(parser.configKeyDomain))
        val userAgentKey = configKeys.filterIsInstance<ConfigKey.UserAgent>().single()
        assertEquals(UserAgents.KOTOTORO, userAgentKey.defaultValue)
        assertEquals(UserAgents.KOTOTORO, parser.getRequestHeaders()["User-Agent"])
        assertNull(parser.getRequestHeaders()["Accept"])

        assertEquals(
            "https://$defaultDomain/posts.json?page=1&limit=20&tags=",
            parser.listUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY),
        )
        assertEquals(
            "https://$defaultDomain/posts.json?page=2&limit=20&tags=sample_hit+order%3Ascore",
            parser.listUrl(2, SortOrder.RATING, ContentListFilter(query = "sample_hit")),
        )
        assertEquals(
            "https://$defaultDomain/posts.json?page=1&limit=20&tags=order%3Afavcount",
            parser.listUrl(1, SortOrder.POPULARITY, ContentListFilter.EMPTY),
        )
        assertEquals(
            "https://$defaultDomain/posts.json?page=1&limit=20&tags=rating%3Ag%2Cs+order%3Afavcount",
            parser.listUrl(
                1,
                SortOrder.POPULARITY,
                ContentListFilter(contentRating = setOf(ContentRating.SAFE)),
            ),
        )
        assertEquals(
            "https://$defaultDomain/posts.json?page=1&limit=20&tags=rating%3Aq",
            parser.listUrl(
                1,
                SortOrder.NEWEST,
                ContentListFilter(contentRating = setOf(ContentRating.SUGGESTIVE)),
            ),
        )
        assertEquals(
            "https://$defaultDomain/posts.json?page=1&limit=20&tags=rating%3Ae",
            parser.listUrl(
                1,
                SortOrder.NEWEST,
                ContentListFilter(contentRating = setOf(ContentRating.ADULT)),
            ),
        )
        assertEquals(
            "https://$defaultDomain/posts.json?page=1&limit=20&tags=rating%3Ag%2Cs%2Cq%2Ce",
            parser.listUrl(1, SortOrder.NEWEST, ContentListFilter(contentRating = ContentRating.entries.toSet())),
        )
        // 两个普通 tag 已占满匿名额度，排序元标签必须省略，评级元标签不占额度
        assertEquals(
            "https://$defaultDomain/posts.json?page=1&limit=20&tags=one+two+rating%3Ag%2Cs",
            parser.listUrl(
                1,
                SortOrder.RATING,
                ContentListFilter(
                    query = "one two",
                    contentRating = setOf(ContentRating.SAFE),
                ),
            ),
        )
        assertEquals(
            "https://$defaultDomain/posts.json?page=1&limit=20&tags=cat_ears+-smile+rating%3Ag%2Cs",
            parser.listUrl(
                1,
                SortOrder.RATING,
                ContentListFilter(
                    tags = setOf(ContentTag("cat_ears", "cat_ears", parser.source)),
                    tagsExclude = setOf(ContentTag("smile", "smile", parser.source)),
                    contentRating = setOf(ContentRating.SAFE),
                ),
            ),
        )
    }

    @Test
    fun `list parses valid image posts and filters hidden and non image posts`() = runBlocking {
        val capturedHeaders = mutableListOf<okhttp3.Headers>()
        val context = jsonContext(
            listUrl,
            extraFixtures = mapOf(listUrl to "danbooru/list.json"),
            transformBody = { request, body ->
                capturedHeaders += request.headers
                body
            },
        )
        val parser = Danbooru(context)

        val items = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)

        assertEquals(listOf(listUrl), context.requests)
        assertEquals("application/json", capturedHeaders.single()["Accept"])
        assertEquals(UserAgents.KOTOTORO, capturedHeaders.single()["User-Agent"])
        assertEquals(2, items.size)
        assertEquals(listOf("posts/9100001", "posts/9100002"), items.map { it.url })
        val first = items[0]
        assertEquals(parser.generateUid("post/9100001"), first.id)
        assertEquals("Post #9100001", first.title)
        assertEquals("posts/9100001", first.url)
        assertEquals("https://$defaultDomain/posts/9100001", first.publicUrl)
        assertEquals(
            "https://cdn.donmai.us/180x180/aa/aa/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.jpg",
            first.coverUrl,
        )
        assertEquals(
            "https://cdn.donmai.us/sample/aa/aa/sample-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.jpg",
            first.largeCoverUrl,
        )
        assertEquals(RATING_UNKNOWN, first.rating)
        assertEquals(ContentRating.SAFE, first.contentRating)
        assertEquals(ContentParserSource.DANBOORU, first.source)
        assertEquals(setOf("sample_artist"), first.authors)
        assertTrue(first.altTitles.isEmpty())
        assertNull(first.state)
        assertNull(first.description)
        assertNull(first.chapters)
        assertEquals(
            setOf(
                "1girl",
                "solo",
                "smile",
                "sample_character",
                "sample_series",
                "sample_artist",
                "highres",
            ),
            first.tags.mapTo(linkedSetOf()) { it.key },
        )
        assertTrue(first.tags.all { it.title == it.key && it.source == ContentParserSource.DANBOORU })

        val second = items[1]
        assertEquals("Post #9100002", second.title)
        assertEquals("posts/9100002", second.url)
        assertEquals(ContentRating.SAFE, second.contentRating)
        assertEquals(
            "https://cdn.donmai.us/sample/bb/bb/sample-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb.jpg",
            second.largeCoverUrl,
        )
        assertEquals(
            setOf("1girl", "sample_tag", "sample_artist"),
            second.tags.mapTo(linkedSetOf()) { it.key },
        )
    }

    @Test
    fun `mirror domain drives requests and links while ids stay domain independent`() = runBlocking {
        val defaultParser = Danbooru(OfflineContentLoaderContext())
        val expectedId = defaultParser.generateUid("post/9100001")
        val mirrorListUrl = "https://$mirrorDomain/posts.json?page=1&limit=20&tags="
        val mirrorDetailUrl = "https://$mirrorDomain/posts/9100001.json"
        val context = jsonContext(
            mirrorListUrl,
            mirrorDetailUrl,
            extraFixtures = mapOf(
                mirrorListUrl to "danbooru/list.json",
                mirrorDetailUrl to "danbooru/detail.json",
            ),
        )
        val parser = Danbooru(context)
        (parser.config as SourceConfigMock).set(parser.configKeyDomain, mirrorDomain)

        assertEquals(mirrorDomain, parser.domain)
        assertEquals(mirrorListUrl, parser.listUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY))
        val items = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val first = items.first()
        assertEquals(expectedId, first.id)
        assertEquals("https://$mirrorDomain/posts/9100001", first.publicUrl)

        val details = parser.getDetails(first)
        val chapters = details.chapters.orEmpty()
        assertEquals(1, chapters.size)
        val pages = parser.getPages(chapters.single())
        assertEquals(
            "https://cdn.donmai.us/original/aa/aa/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.jpg",
            pages.single().url,
        )
        assertEquals(listOf(mirrorListUrl, mirrorDetailUrl, mirrorDetailUrl), context.requests)
    }

    @Test
    fun `search parses hit and returns empty for both garbage queries`() = runBlocking {
        val hitUrl = "https://$defaultDomain/posts.json?page=1&limit=20&tags=sample_character"
        val garbageUrl = "https://$defaultDomain/posts.json?page=1&limit=20&tags=zzqxjvkwp"
        val secondGarbageUrl = "https://$defaultDomain/posts.json?page=1&limit=20&tags=qwertyuiop987654"
        val context = jsonContext(
            hitUrl,
            garbageUrl,
            secondGarbageUrl,
            extraFixtures = mapOf(
                hitUrl to "danbooru/search-hit.json",
                garbageUrl to "danbooru/empty.json",
                secondGarbageUrl to "danbooru/empty.json",
            ),
        )
        val parser = Danbooru(context)

        val hits = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "sample_character"))
        assertEquals(1, hits.size)
        assertEquals(parser.generateUid("post/9100005"), hits.single().id)
        assertEquals("Post #9100005", hits.single().title)
        assertEquals(
            "https://cdn.donmai.us/sample/ee/ee/sample-eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee.jpg",
            hits.single().largeCoverUrl,
        )

        assertTrue(parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "zzqxjvkwp")).isEmpty())
        assertTrue(
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "qwertyuiop987654")).isEmpty(),
        )
        assertEquals(listOf(hitUrl, garbageUrl, secondGarbageUrl), context.requests)
    }

    @Test
    fun `pages above one thousand return empty without network request`() = runBlocking {
        val context = OfflineContentLoaderContext()
        val parser = Danbooru(context)

        assertTrue(parser.getListPage(1001, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertTrue(parser.getListPage(5000, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertTrue(context.requests.isEmpty())
    }

    @Test
    fun `out of range last allowed page returning empty array is handled`() = runBlocking {
        val page1000Url = "https://$defaultDomain/posts.json?page=1000&limit=20&tags="
        val context = jsonContext(
            page1000Url,
            extraFixtures = mapOf(page1000Url to "danbooru/empty.json"),
        )
        val parser = Danbooru(context)

        assertTrue(parser.getListPage(1000, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertEquals(listOf(page1000Url), context.requests)
    }

    @Test
    fun `details parse all tag categories and pages expose original image`() = runBlocking {
        val tagSearchUrl = "https://$defaultDomain/posts.json?page=1&limit=20&tags=sample_character"
        val context = jsonContext(
            listUrl,
            detailUrl,
            tagSearchUrl,
            extraFixtures = mapOf(
                listUrl to "danbooru/list.json",
                detailUrl to "danbooru/detail.json",
                tagSearchUrl to "danbooru/search-hit.json",
            ),
        )
        val parser = Danbooru(context)
        val base = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()
        val details = parser.getDetails(base)

        assertEquals("Post #9100001", details.title)
        assertEquals(
            "https://cdn.donmai.us/180x180/aa/aa/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.jpg",
            details.coverUrl,
        )
        assertEquals(
            "https://cdn.donmai.us/sample/aa/aa/sample-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.jpg",
            details.largeCoverUrl,
        )
        assertEquals(setOf("sample_artist"), details.authors)
        assertEquals(ContentRating.SAFE, details.contentRating)
        assertEquals(
            setOf(
                "1girl",
                "solo",
                "smile",
                "sample_character",
                "sample_series",
                "sample_artist",
                "highres",
                "commentary_request",
            ),
            details.tags.mapTo(linkedSetOf()) { it.key },
        )
        assertTrue(details.tags.all { it.title == it.key && it.source == ContentParserSource.DANBOORU })

        val chapters = details.chapters
        assertNotNull(chapters)
        assertEquals(1, chapters!!.size)
        val chapter = chapters.single()
        assertEquals(base.id, chapter.id)
        assertNull(chapter.title)
        assertEquals(1f, chapter.number)
        assertEquals(0, chapter.volume)
        assertEquals("posts/9100001", chapter.url)
        assertNull(chapter.scanlator)
        assertEquals(
            OffsetDateTime.parse("2026-01-02T03:04:05.678-05:00").toInstant().toEpochMilli(),
            chapter.uploadDate,
        )
        assertNull(chapter.branch)
        assertEquals(ContentParserSource.DANBOORU, chapter.source)

        val pages = parser.getPages(chapter)
        assertEquals(1, pages.size)
        val page = pages.single()
        assertEquals(parser.generateUid("post/9100001#page:1"), page.id)
        assertEquals(
            "https://cdn.donmai.us/original/aa/aa/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.jpg",
            page.url,
        )
        assertEquals(
            "https://cdn.donmai.us/sample/aa/aa/sample-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.jpg",
            page.preview,
        )
        assertNull(page.headers)
        assertEquals(ContentParserSource.DANBOORU, page.source)
        assertEquals(page.url, parser.getPageUrl(page))

        // 详情页提取的站点 tag 直接作为筛选条件点击
        val clickedTag = details.tags.first { it.key == "sample_character" }
        val hits = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(clickedTag)))
        assertEquals(1, hits.size)
        assertEquals("Post #9100005", hits.single().title)
        assertEquals(listOf(listUrl, detailUrl, detailUrl, tagSearchUrl), context.requests)
    }

    @Test
    fun `hidden and video posts are filtered from pages and detail chapters`() = runBlocking {
        val unsupportedBodies = listOf(
            detailBody(
                ext = "mp4",
                fileUrl = "https://cdn.donmai.us/original/x.mp4",
                largeFileUrl = "https://cdn.donmai.us/original/x.mp4",
            ),
            detailBody(
                ext = "webm",
                fileUrl = "https://cdn.donmai.us/original/x.webm",
                largeFileUrl = "https://cdn.donmai.us/original/x.webm",
            ),
            detailBody(
                ext = "zip",
                fileUrl = "https://cdn.donmai.us/original/x.zip",
                largeFileUrl = "https://cdn.donmai.us/original/x.zip",
            ),
            detailBody(
                ext = "jpg",
                fileUrl = null,
                largeFileUrl = null,
                previewFileUrl = "https://cdn.donmai.us/180x180/x.jpg",
            ),
        )
        for (body in unsupportedBodies) {
            val context = jsonContext(
                detailUrl,
                extraFixtures = mapOf(detailUrl to "danbooru/detail.json"),
                transformBody = { _, _ -> body },
            )
            val parser = Danbooru(context)
            val details = parser.getDetails(seed())
            assertTrue(details.chapters.isNullOrEmpty(), "Unsupported media must have no chapters: $body")
            assertTrue(parser.getPages(chapter()).isEmpty(), "Unsupported media must have no pages: $body")
        }
    }

    @Test
    fun `large file url is accepted as fallback when original file url is missing`() = runBlocking {
        val body = detailBody(
            ext = "jpg",
            fileUrl = null,
            largeFileUrl = "https://cdn.donmai.us/sample/fallback.jpg",
            rating = "q",
        )
        val context = jsonContext(
            detailUrl,
            extraFixtures = mapOf(detailUrl to "danbooru/detail.json"),
            transformBody = { _, _ -> body },
        )
        val parser = Danbooru(context)

        val pages = parser.getPages(chapter())
        assertEquals(1, pages.size)
        assertEquals("https://cdn.donmai.us/sample/fallback.jpg", pages.single().url)
        assertEquals("https://cdn.donmai.us/sample/fallback.jpg", pages.single().preview)
        val details = parser.getDetails(seed())
        assertEquals(ContentRating.SUGGESTIVE, details.contentRating)
        assertEquals(1, details.chapters.orEmpty().size)
    }

    @Test
    fun `api error json and malformed responses throw parse exception with url`() = runBlocking {
        val errorListUrl = listUrl
        val errorContext = jsonContext(
            errorListUrl,
            extraFixtures = mapOf(errorListUrl to "danbooru/error.json"),
        )
        val listError = assertThrows<ParseException> {
            Danbooru(errorContext).getListPage(
                1,
                SortOrder.NEWEST,
                ContentListFilter.EMPTY,
            )
        }
        assertEquals(errorListUrl, listError.url)
        assertTrue(listError.shortMessage.orEmpty().contains("TagLimitError"))
        assertTrue(listError.message.orEmpty().contains(errorListUrl))

        val invalidJsonBody = "<!DOCTYPE html><title>Just a moment...</title>"
        val invalidContext = jsonContext(
            listUrl,
            extraFixtures = mapOf(listUrl to "danbooru/list.json"),
            transformBody = { _, _ -> invalidJsonBody },
        )
        val invalidError = assertThrows<ParseException> {
            Danbooru(invalidContext).getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertEquals(listUrl, invalidError.url)

        val missingIdContext = jsonContext(
            listUrl,
            extraFixtures = mapOf(listUrl to "danbooru/list.json"),
            transformBody = { _, _ -> """[{"file_url":"https://cdn.donmai.us/original/no-id.jpg"}]""" },
        )
        val missingIdError = assertThrows<ParseException> {
            Danbooru(missingIdContext).getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertEquals(listUrl, missingIdError.url)

        val emptyDetailContext = jsonContext(
            detailUrl,
            extraFixtures = mapOf(detailUrl to "danbooru/detail.json"),
            transformBody = { _, _ -> "{}" },
        )
        val missingDetailError = assertThrows<ParseException> {
            Danbooru(emptyDetailContext).getDetails(seed())
        }
        assertEquals(detailUrl, missingDetailError.url)

        val invalidUrlParser = Danbooru(OfflineContentLoaderContext())
        val invalidUrlError = assertThrows<ParseException> {
            invalidUrlParser.getPages(chapter(url = "posts/notanid"))
        }
        assertEquals("https://$defaultDomain/posts/notanid", invalidUrlError.url)
    }

    @Test
    fun `anonymous tag limit is validated before network request`() = runBlocking {
        val context = OfflineContentLoaderContext()
        val parser = Danbooru(context)
        val overLimitFilters = listOf(
            ContentListFilter(query = "one two three") to
                "https://$defaultDomain/posts.json?page=1&limit=20&tags=one+two+three",
            ContentListFilter(
                query = "one",
                tags = setOf(ContentTag("two", "two", parser.source)),
                tagsExclude = setOf(ContentTag("three", "three", parser.source)),
            ) to "https://$defaultDomain/posts.json?page=1&limit=20&tags=one+two+-three",
            ContentListFilter(
                tags = setOf(
                    ContentTag("one", "one", parser.source),
                    ContentTag("two", "two", parser.source),
                    ContentTag("three", "three", parser.source),
                ),
            ) to "https://$defaultDomain/posts.json?page=1&limit=20&tags=one+two+three",
        )
        for ((filter, expectedUrl) in overLimitFilters) {
            val error = assertThrows<ParseException> {
                parser.getListPage(1, SortOrder.NEWEST, filter)
            }
            assertTrue(
                error.shortMessage.orEmpty().contains("Danbooru 匿名查询最多支持 2 个标签"),
                "unexpected message: ${error.shortMessage}",
            )
            assertEquals(expectedUrl, error.url)
        }
        assertTrue(context.requests.isEmpty())
    }

    @Test
    fun `http errors 404 410 and 422 become parse exception with url`() = runBlocking {
        val notFoundDetail = jsonContext(
            detailUrl,
            extraFixtures = mapOf(detailUrl to "danbooru/detail.json"),
            responseCodes = mapOf(detailUrl to 404),
        )
        val detailError = assertThrows<ParseException> {
            Danbooru(notFoundDetail).getDetails(seed())
        }
        assertEquals(detailUrl, detailError.url)
        assertTrue(detailError.cause is HttpStatusException)

        val page1000Url = "https://$defaultDomain/posts.json?page=1000&limit=20&tags="
        val goneContext = jsonContext(
            page1000Url,
            extraFixtures = mapOf(page1000Url to "danbooru/error.json"),
            responseCodes = mapOf(page1000Url to 410),
        )
        val goneError = assertThrows<ParseException> {
            Danbooru(goneContext).getListPage(1000, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertEquals(page1000Url, goneError.url)

        val unprocessableContext = jsonContext(
            listUrl,
            extraFixtures = mapOf(listUrl to "danbooru/error.json"),
            responseCodes = mapOf(listUrl to 422),
        )
        val unprocessableError = assertThrows<ParseException> {
            Danbooru(unprocessableContext).getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertEquals(listUrl, unprocessableError.url)
    }

}
