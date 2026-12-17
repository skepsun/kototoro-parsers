package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.Request
import org.json.JSONException
import org.jsoup.HttpStatusException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.exception.NotFoundException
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

internal class YandereTest {

    private val domain = "yande.re"
    private val jsonType = "application/json; charset=utf-8"
    private val tagsUrl = "https://$domain/tag.json?order=count&limit=50"
    private val listUrl = "https://$domain/post.json?page=1&limit=20&tags="
    private val detailUrl = "https://$domain/post.json?tags=id:9100001"

    private val fileUrl =
        "https://files.yande.re/image/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/" +
            "yande.re%209100001%20sample_character%20sample_series%20sample_tag.jpg"
    private val sampleUrl =
        "https://files.yande.re/sample/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/" +
            "yande.re%209100001%20sample%20sample_character%20sample_series%20sample_tag.jpg"
    private val previewUrl =
        "https://assets.yande.re/data/preview/aa/aa/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.jpg"
    private val jpegUrl =
        "https://files.yande.re/jpeg/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/" +
            "yande.re%209100001%20sample_character%20sample_series%20sample_tag.jpg"

    private fun jsonContext(
        fixtures: Map<String, String>,
        responseCodes: Map<String, Int> = emptyMap(),
        transformBody: (Request, String) -> String = { _, body -> body },
    ): OfflineContentLoaderContext {
        return OfflineContentLoaderContext(
            fixtures = fixtures,
            responseCodes = responseCodes,
            responseTypes = fixtures.keys.associateWith { jsonType },
            transformBody = transformBody,
        )
    }

    private fun seed(
        url: String = "post/show/9100001",
        source: ContentParserSource = ContentParserSource.YANDERE,
    ): Content = Content(
        id = 1L,
        title = "Old title",
        altTitles = emptySet(),
        url = url,
        publicUrl = "https://$domain/$url",
        rating = RATING_UNKNOWN,
        contentRating = null,
        coverUrl = null,
        tags = emptySet(),
        state = null,
        authors = emptySet(),
        source = source,
    )

    private fun chapter(
        url: String = "post/show/9100001",
        source: ContentParserSource = ContentParserSource.YANDERE,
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

    private fun postJson(
        id: Long? = 9100001L,
        tags: String? = "sample_character sample_tag",
        author: String? = "sample_author",
        rating: String? = "s",
        createdAt: Long? = 1700000000L,
        previewUrl: String? = this.previewUrl,
        sampleUrl: String? = this.sampleUrl,
        fileUrl: String? = this.fileUrl,
        jpegUrl: String? = this.jpegUrl,
    ): String {
        fun quoted(value: String?): String {
            if (value == null) {
                return "null"
            }
            return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        }
        val idField = id?.let { "\"id\":$it," }.orEmpty()
        return "{$idField" +
            "\"tags\":${quoted(tags)}," +
            "\"created_at\":${createdAt ?: "null"}," +
            "\"author\":${quoted(author)}," +
            "\"rating\":${quoted(rating)}," +
            "\"preview_url\":${quoted(previewUrl)}," +
            "\"sample_url\":${quoted(sampleUrl)}," +
            "\"file_url\":${quoted(fileUrl)}," +
            "\"jpeg_url\":${quoted(jpegUrl)}}"
    }

    @Test
    fun `configuration capabilities filters and url building match site`() = runBlocking {
        val parserContext = jsonContext(mapOf(tagsUrl to "yandere/tags.json"))
        val parser = Yandere(parserContext)

        assertEquals(domain, parser.domain)
        assertEquals(listOf(domain), parser.configKeyDomain.presetValues.toList())
        assertEquals(setOf(SortOrder.NEWEST, SortOrder.RATING), parser.availableSortOrders)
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
        assertEquals(
            listOf("sample_tag", "sample_character", "sample_series", "sample_other"),
            options.availableTags.map { it.key },
        )
        assertEquals(
            listOf("sample_tag", "sample_character", "sample_series", "sample_other"),
            options.availableTags.map { it.title },
        )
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
            "https://$domain/post.json?page=1&limit=20&tags=",
            parser.listUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY),
        )
        assertEquals(
            "https://$domain/post.json?page=2&limit=20&tags=sample_hit+order%3Ascore",
            parser.listUrl(2, SortOrder.RATING, ContentListFilter(query = "sample_hit")),
        )
        assertEquals(
            "https://$domain/post.json?page=1&limit=20&tags=sample+hit+order%3Ascore",
            parser.listUrl(1, SortOrder.RATING, ContentListFilter(query = "sample hit")),
        )
        assertEquals(
            "https://$domain/post.json?page=1&limit=20&tags=rating%3As",
            parser.listUrl(
                1,
                SortOrder.NEWEST,
                ContentListFilter(contentRating = setOf(ContentRating.SAFE)),
            ),
        )
        assertEquals(
            "https://$domain/post.json?page=1&limit=20&tags=rating%3Aq",
            parser.listUrl(
                1,
                SortOrder.NEWEST,
                ContentListFilter(contentRating = setOf(ContentRating.SUGGESTIVE)),
            ),
        )
        assertEquals(
            "https://$domain/post.json?page=1&limit=20&tags=rating%3Ae",
            parser.listUrl(
                1,
                SortOrder.NEWEST,
                ContentListFilter(contentRating = setOf(ContentRating.ADULT)),
            ),
        )
        // Moebooru 的 rating: 只取最后一个值，两两组合必须用排除未选分级表达
        assertEquals(
            "https://$domain/post.json?page=1&limit=20&tags=-rating%3Ae",
            parser.listUrl(
                1,
                SortOrder.NEWEST,
                ContentListFilter(contentRating = setOf(ContentRating.SAFE, ContentRating.SUGGESTIVE)),
            ),
        )
        assertEquals(
            "https://$domain/post.json?page=1&limit=20&tags=-rating%3Aq",
            parser.listUrl(
                1,
                SortOrder.NEWEST,
                ContentListFilter(contentRating = setOf(ContentRating.SAFE, ContentRating.ADULT)),
            ),
        )
        assertEquals(
            "https://$domain/post.json?page=1&limit=20&tags=-rating%3As",
            parser.listUrl(
                1,
                SortOrder.NEWEST,
                ContentListFilter(contentRating = setOf(ContentRating.SUGGESTIVE, ContentRating.ADULT)),
            ),
        )
        assertEquals(
            "https://$domain/post.json?page=1&limit=20&tags=",
            parser.listUrl(1, SortOrder.NEWEST, ContentListFilter(contentRating = ContentRating.entries.toSet())),
        )
        assertEquals(
            "https://$domain/post.json?page=1&limit=20&tags=order%3Ascore",
            parser.listUrl(1, SortOrder.RATING, ContentListFilter(contentRating = ContentRating.entries.toSet())),
        )
        assertEquals(
            "https://$domain/post.json?page=1&limit=20&tags=" +
                "sample_character+sample_tag+-sample_other+rating%3As+order%3Ascore",
            parser.listUrl(
                1,
                SortOrder.RATING,
                ContentListFilter(
                    query = "sample_character",
                    tags = setOf(ContentTag("sample_tag", "sample_tag", parser.source)),
                    tagsExclude = setOf(ContentTag("sample_other", "sample_other", parser.source)),
                    contentRating = setOf(ContentRating.SAFE),
                ),
            ),
        )
        assertEquals(
            "https://$domain/post.json?page=1&limit=20&tags=-already_excluded",
            parser.listUrl(
                1,
                SortOrder.NEWEST,
                ContentListFilter(
                    tagsExclude = setOf(
                        ContentTag("already_excluded", "-already_excluded", parser.source),
                    ),
                ),
            ),
        )
        assertEquals(
            "https://$domain/post.json?page=1&limit=20&tags=appraiser_%28female%29",
            parser.listUrl(1, SortOrder.NEWEST, ContentListFilter(query = "appraiser_(female)")),
        )
    }

    @Test
    fun `non positive pages return empty without network request`() = runBlocking {
        val context = OfflineContentLoaderContext()
        val parser = Yandere(context)

        assertTrue(parser.getListPage(0, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertTrue(parser.getListPage(-1, SortOrder.RATING, ContentListFilter(query = "sample_tag")).isEmpty())
        assertTrue(context.requests.isEmpty())
    }

    @Test
    fun `list parses posts and sends json accept header`() = runBlocking {
        val capturedHeaders = mutableListOf<Headers>()
        val context = jsonContext(
            fixtures = mapOf(listUrl to "yandere/posts.json"),
            transformBody = { request, body ->
                capturedHeaders += request.headers
                body
            },
        )
        val parser = Yandere(context)
        val items = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)

        assertEquals(3, items.size)
        val first = items.first()
        assertEquals(parser.generateUid("post/9100001"), first.id)
        assertEquals("Post #9100001", first.title)
        assertTrue(first.altTitles.isEmpty())
        assertEquals("post/show/9100001", first.url)
        assertEquals("https://$domain/post/show/9100001", first.publicUrl)
        assertEquals(RATING_UNKNOWN, first.rating)
        assertEquals(ContentRating.SAFE, first.contentRating)
        assertEquals(previewUrl, first.coverUrl)
        assertEquals(sampleUrl, first.largeCoverUrl)
        assertEquals(
            listOf("sample_character", "sample_series", "sample_tag"),
            first.tags.map { it.key },
        )
        assertEquals(
            listOf("sample_character", "sample_series", "sample_tag"),
            first.tags.map { it.title },
        )
        assertTrue(first.tags.all { it.source == ContentParserSource.YANDERE })
        assertEquals(setOf("sample_author"), first.authors)
        assertNull(first.state)
        assertEquals(ContentParserSource.YANDERE, first.source)

        assertEquals(ContentRating.SUGGESTIVE, items[1].contentRating)
        assertEquals(ContentRating.ADULT, items[2].contentRating)
        assertEquals(listOf(listUrl), context.requests)
        assertEquals(1, capturedHeaders.size)
        assertEquals("application/json", capturedHeaders.single()["Accept"])
        assertEquals(UserAgents.KOTOTORO, capturedHeaders.single()["User-Agent"])
    }

    @Test
    fun `search returns hits and empty for garbage and out of range pages`() = runBlocking {
        val searchUrl = "https://$domain/post.json?page=1&limit=20&tags=sample_character"
        val garbage1 = "https://$domain/post.json?page=1&limit=20&tags=zzqxjvkwp"
        val garbage2 = "https://$domain/post.json?page=1&limit=20&tags=qwertyuiop987654"
        val page1000Url = "https://$domain/post.json?page=1000&limit=20&tags="
        val outOfRangeUrl = "https://$domain/post.json?page=100000&limit=20&tags="
        val context = jsonContext(
            fixtures = mapOf(
                searchUrl to "yandere/posts.json",
                garbage1 to "yandere/search_empty.json",
                garbage2 to "yandere/search_empty.json",
                page1000Url to "yandere/posts.json",
                outOfRangeUrl to "yandere/search_empty.json",
            ),
        )
        val parser = Yandere(context)

        val hits = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(query = "sample_character"),
        )
        assertTrue(hits.isNotEmpty())
        assertTrue(parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(query = "zzqxjvkwp"),
        ).isEmpty())
        assertTrue(parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(query = "qwertyuiop987654"),
        ).isEmpty())
        assertTrue(parser.getListPage(1000, SortOrder.NEWEST, ContentListFilter.EMPTY).isNotEmpty())
        assertTrue(parser.getListPage(100000, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertEquals(
            listOf(searchUrl, garbage1, garbage2, page1000Url, outOfRangeUrl),
            context.requests,
        )
    }

    @Test
    fun `details pages and tag click parse single post image set`() = runBlocking {
        val tagSearchUrl = "https://$domain/post.json?page=1&limit=20&tags=sample_character"
        val context = jsonContext(
            fixtures = mapOf(
                listUrl to "yandere/posts.json",
                detailUrl to "yandere/detail.json",
                tagSearchUrl to "yandere/posts.json",
            ),
        )
        val parser = Yandere(context)
        val base = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()
        val details = parser.getDetails(base)

        assertEquals("Post #9100001", details.title)
        assertEquals(previewUrl, details.coverUrl)
        assertEquals(sampleUrl, details.largeCoverUrl)
        assertEquals(setOf("sample_author"), details.authors)
        assertEquals(ContentRating.SAFE, details.contentRating)
        assertEquals(
            setOf("sample_character", "sample_series", "sample_tag"),
            details.tags.mapTo(linkedSetOf()) { it.key },
        )
        assertTrue(details.tags.all { it.title == it.key && it.source == ContentParserSource.YANDERE })

        val chapters = details.chapters.orEmpty()
        assertEquals(1, chapters.size)
        val chapter = chapters.single()
        assertEquals(base.id, chapter.id)
        assertNull(chapter.title)
        assertEquals(1f, chapter.number)
        assertEquals(0, chapter.volume)
        assertEquals("post/show/9100001", chapter.url)
        assertNull(chapter.scanlator)
        assertEquals(1700000000000L, chapter.uploadDate)
        assertNull(chapter.branch)
        assertEquals(ContentParserSource.YANDERE, chapter.source)

        val pages = parser.getPages(chapter)
        assertEquals(1, pages.size)
        val page = pages.single()
        assertEquals(parser.generateUid("post/9100001#page:1"), page.id)
        assertEquals(fileUrl, page.url)
        assertEquals(previewUrl, page.preview)
        assertNull(page.headers)
        assertEquals(ContentParserSource.YANDERE, page.source)
        assertEquals(page.url, parser.getPageUrl(page))

        val clickedTag = details.tags.first { it.key == "sample_character" }
        val hits = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(tags = setOf(clickedTag)),
        )
        assertTrue(hits.isNotEmpty())
        assertEquals(
            listOf(listUrl, detailUrl, detailUrl, tagSearchUrl),
            context.requests,
        )
    }

    @Test
    fun `page image url falls back through jpeg and sample and missing image throws`() = runBlocking {
        val jpegContext = jsonContext(
            fixtures = mapOf(detailUrl to "yandere/detail.json"),
            transformBody = { _, _ ->
                "[${postJson(fileUrl = null, jpegUrl = jpegUrl, sampleUrl = sampleUrl)}]"
            },
        )
        val jpegPage = Yandere(jpegContext).getPages(chapter()).single()
        assertEquals(jpegUrl, jpegPage.url)
        assertEquals(previewUrl, jpegPage.preview)

        val sampleContext = jsonContext(
            fixtures = mapOf(detailUrl to "yandere/detail.json"),
            transformBody = { _, _ ->
                "[${postJson(fileUrl = null, jpegUrl = null, sampleUrl = sampleUrl)}]"
            },
        )
        val samplePage = Yandere(sampleContext).getPages(chapter()).single()
        assertEquals(sampleUrl, samplePage.url)
        assertEquals(previewUrl, samplePage.preview)

        val previewFallbackContext = jsonContext(
            fixtures = mapOf(detailUrl to "yandere/detail.json"),
            transformBody = { _, _ ->
                "[${postJson(previewUrl = null)}]"
            },
        )
        val previewFallbackPage = Yandere(previewFallbackContext).getPages(chapter()).single()
        assertEquals(fileUrl, previewFallbackPage.url)
        assertEquals(sampleUrl, previewFallbackPage.preview)

        val missingImageContext = jsonContext(
            fixtures = mapOf(detailUrl to "yandere/detail.json"),
            transformBody = { _, _ ->
                "[${postJson(fileUrl = null, jpegUrl = null, sampleUrl = null)}]"
            },
        )
        val missingImageError = assertThrows<ParseException> {
            Yandere(missingImageContext).getPages(chapter())
        }
        assertEquals(detailUrl, missingImageError.url)
        assertTrue(missingImageError.shortMessage.orEmpty().contains("Yandere"))
        assertTrue(missingImageError.shortMessage.orEmpty().contains("image"))

        val absoluteUrlContext = jsonContext(
            fixtures = mapOf(detailUrl to "yandere/detail.json"),
        )
        val absolutePage = Yandere(absoluteUrlContext)
            .getPages(chapter(url = "https://$domain/post/show/9100001"))
            .single()
        assertEquals(fileUrl, absolutePage.url)
    }

    @Test
    fun `list falls back to sample cover and handles missing optional fields`() = runBlocking {
        val body = "[" + postJson(
            id = 9100010L,
            tags = "  sample_one   sample_two  ",
            author = "  ",
            rating = "q",
            createdAt = null,
            previewUrl = null,
            sampleUrl = sampleUrl,
            fileUrl = null,
            jpegUrl = null,
        ) + "]"
        val context = jsonContext(
            fixtures = mapOf(listUrl to "yandere/posts.json"),
            transformBody = { _, _ -> body },
        )
        val item = Yandere(context)
            .getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
            .single()

        assertEquals(parserUid("post/9100010"), item.id)
        assertEquals(sampleUrl, item.coverUrl)
        assertEquals(sampleUrl, item.largeCoverUrl)
        assertEquals(ContentRating.SUGGESTIVE, item.contentRating)
        assertTrue(item.authors.isEmpty())
        assertEquals(listOf("sample_one", "sample_two"), item.tags.map { it.key })
    }

    @Test
    fun `json errors and malformed fields throw parse exception with url`() = runBlocking {
        val errorContext = jsonContext(mapOf(listUrl to "yandere/error.json"))
        val listError = assertThrows<ParseException> {
            Yandere(errorContext).getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertEquals(listUrl, listError.url)
        assertTrue(listError.shortMessage.orEmpty().contains("Yandere API error"))
        assertTrue(listError.shortMessage.orEmpty().contains("access denied"))
        assertTrue(listError.message.orEmpty().contains(listUrl))

        val detailErrorContext = jsonContext(mapOf(detailUrl to "yandere/error.json"))
        val detailError = assertThrows<ParseException> {
            Yandere(detailErrorContext).getDetails(seed())
        }
        assertEquals(detailUrl, detailError.url)
        assertTrue(detailError.shortMessage.orEmpty().contains("access denied"))

        val invalidJsonBody = "<!DOCTYPE html><title>Just a moment...</title>"
        val invalidContext = jsonContext(
            fixtures = mapOf(listUrl to "yandere/posts.json"),
            transformBody = { _, _ -> invalidJsonBody },
        )
        val invalidError = assertThrows<ParseException> {
            Yandere(invalidContext).getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertEquals(listUrl, invalidError.url)
        assertTrue(invalidError.cause is JSONException)

        val missingIdContext = jsonContext(
            fixtures = mapOf(listUrl to "yandere/posts.json"),
            transformBody = { _, _ -> "[${postJson(id = null)}]" },
        )
        val missingIdError = assertThrows<ParseException> {
            Yandere(missingIdContext).getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertEquals(listUrl, missingIdError.url)
        assertTrue(missingIdError.shortMessage.orEmpty().contains("missing post id"))

        val nonObjectEntryContext = jsonContext(
            fixtures = mapOf(listUrl to "yandere/posts.json"),
            transformBody = { _, _ -> "[1]" },
        )
        val nonObjectError = assertThrows<ParseException> {
            Yandere(nonObjectEntryContext).getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertEquals(listUrl, nonObjectError.url)
        assertTrue(nonObjectError.cause is JSONException)

        val emptyDetailContext = jsonContext(
            fixtures = mapOf(detailUrl to "yandere/detail.json"),
            transformBody = { _, _ -> "[]" },
        )
        val emptyDetailError = assertThrows<ParseException> {
            Yandere(emptyDetailContext).getDetails(seed())
        }
        assertEquals(detailUrl, emptyDetailError.url)
        assertTrue(emptyDetailError.shortMessage.orEmpty().contains("not found"))

        val missingDetailIdContext = jsonContext(
            fixtures = mapOf(detailUrl to "yandere/detail.json"),
            transformBody = { _, _ -> "[${postJson(id = null)}]" },
        )
        val missingDetailIdError = assertThrows<ParseException> {
            Yandere(missingDetailIdContext).getDetails(seed())
        }
        assertEquals(detailUrl, missingDetailIdError.url)
        assertTrue(missingDetailIdError.shortMessage.orEmpty().contains("missing post id"))

        val mismatchDetailContext = jsonContext(
            fixtures = mapOf(detailUrl to "yandere/detail.json"),
            transformBody = { _, _ -> "[${postJson(id = 9100099L)}]" },
        )
        val mismatchError = assertThrows<ParseException> {
            Yandere(mismatchDetailContext).getDetails(seed())
        }
        assertEquals(detailUrl, mismatchError.url)
        assertTrue(mismatchError.shortMessage.orEmpty().contains("mismatch"))

        val unexpectedObjectContext = jsonContext(
            fixtures = mapOf(detailUrl to "yandere/detail.json"),
            transformBody = { _, _ -> "{}" },
        )
        val unexpectedObjectError = assertThrows<ParseException> {
            Yandere(unexpectedObjectContext).getDetails(seed())
        }
        assertEquals(detailUrl, unexpectedObjectError.url)

        val invalidUrlParser = Yandere(OfflineContentLoaderContext())
        val invalidDetailUrlError = assertThrows<ParseException> {
            invalidUrlParser.getDetails(seed(url = "posts/notanid"))
        }
        assertEquals("https://$domain/posts/notanid", invalidDetailUrlError.url)
        val invalidPageUrlError = assertThrows<ParseException> {
            invalidUrlParser.getPages(chapter(url = "post/show/notanid"))
        }
        assertEquals("https://$domain/post/show/notanid", invalidPageUrlError.url)

        val tagsErrorContext = jsonContext(mapOf(tagsUrl to "yandere/error.json"))
        val tagsError = assertThrows<ParseException> {
            Yandere(tagsErrorContext).getFilterOptions()
        }
        assertEquals(tagsUrl, tagsError.url)
        assertTrue(tagsError.shortMessage.orEmpty().contains("access denied"))
    }

    @Test
    fun `http and auth errors propagate without becoming parse exceptions`() = runBlocking {
        val notFoundContext = jsonContext(
            fixtures = mapOf(detailUrl to "yandere/error.json"),
            responseCodes = mapOf(detailUrl to 404),
        )
        val notFound = assertThrows<NotFoundException> {
            Yandere(notFoundContext).getDetails(seed())
        }
        assertEquals(detailUrl, notFound.url)
        assertEquals(404, notFound.statusCode)

        val unprocessableUrl = "https://$domain/post.json?page=1&limit=20&tags=rating%3As"
        val unprocessableContext = jsonContext(
            fixtures = mapOf(unprocessableUrl to "yandere/error.json"),
            responseCodes = mapOf(unprocessableUrl to 422),
        )
        val unprocessable = assertThrows<HttpStatusException> {
            Yandere(unprocessableContext).getListPage(
                1,
                SortOrder.NEWEST,
                ContentListFilter(contentRating = setOf(ContentRating.SAFE)),
            )
        }
        assertEquals(unprocessableUrl, unprocessable.url)
        assertEquals(422, unprocessable.statusCode)

        val forbiddenContext = jsonContext(
            fixtures = mapOf(tagsUrl to "yandere/error.json"),
            responseCodes = mapOf(tagsUrl to 403),
        )
        val forbidden = assertThrows<HttpStatusException> {
            Yandere(forbiddenContext).getFilterOptions()
        }
        assertEquals(tagsUrl, forbidden.url)
        assertEquals(403, forbidden.statusCode)

        val authContext = jsonContext(
            fixtures = mapOf(listUrl to "yandere/error.json"),
            responseCodes = mapOf(listUrl to 401),
        )
        val authError = assertThrows<AuthRequiredException> {
            Yandere(authContext).getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertEquals(ContentParserSource.YANDERE, authError.source)
    }

    private fun parserUid(path: String): Long {
        val parser = Yandere(OfflineContentLoaderContext())
        return parser.generateUid(path)
    }
}
