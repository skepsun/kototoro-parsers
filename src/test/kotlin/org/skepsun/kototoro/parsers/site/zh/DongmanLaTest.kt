package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.SourceConfigMock
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid

class DongmanLaTest {

    private val host = "www.dongman.la"

    @Test
    fun `exposes real site capabilities, sort orders, filters and config`() = runBlocking {
        val parser = DongmanLa(OfflineContentLoaderContext())

        assertEquals(listOf("www.dongman.la"), parser.configKeyDomain.presetValues.toList())
        assertEquals("www.dongman.la", parser.configKeyDomain.defaultValue)
        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        val userAgentKey = keys.filterIsInstance<ConfigKey.UserAgent>().single()
        assertEquals(UserAgents.CHROME_DESKTOP, userAgentKey.defaultValue)
        assertEquals(setOf(parser.configKeyDomain, userAgentKey), keys.toSet())

        assertEquals(setOf(SortOrder.UPDATED), parser.availableSortOrders)
        assertTrue(parser.filterCapabilities.isSearchSupported)
        assertFalse(parser.filterCapabilities.isSearchWithFiltersSupported)
        assertFalse(parser.filterCapabilities.isMultipleTagsSupported)
        assertFalse(parser.filterCapabilities.isTagsExclusionSupported)
        assertFalse(parser.filterCapabilities.isYearSupported)
        assertFalse(parser.filterCapabilities.isYearRangeSupported)
        assertFalse(parser.filterCapabilities.isAuthorSearchSupported)
        assertFalse(parser.filterCapabilities.isOriginalLocaleSupported)

        val options = parser.getFilterOptions()
        assertEquals(listOf("地区", "题材"), options.tagGroups.map { it.title })
        assertEquals(6, options.tagGroups[0].tags.size)
        assertEquals(10, options.tagGroups[1].tags.size)
        assertEquals(16, options.availableTags.size)
        assertTrue(options.availableTags.any { it.key == "region:japan" && it.title == "日本" })
        assertTrue(options.availableTags.any { it.key == "region:hongkongtaiwan" && it.title == "港台" })
        assertTrue(options.availableTags.any { it.key == "node:2" && it.title == "少年热血" })
        assertTrue(options.availableTags.any { it.key == "node:10" && it.title == "耽美百合" })
        assertEquals(ContentParserSource.DONGMANLA, options.availableTags.first().source)
        assertEquals(setOf(ContentState.ONGOING, ContentState.FINISHED), options.availableStates)
    }

    @Test
    fun `builds browse, filter, search and chapter urls`() {
        val parser = DongmanLa(OfflineContentLoaderContext())
        val japan = ContentTag("日本", "region:japan", ContentParserSource.DONGMANLA)
        val shonen = ContentTag("少年热血", "node:2", ContentParserSource.DONGMANLA)
        val action = ContentTag("热血", "class:32", ContentParserSource.DONGMANLA)

        assertEquals(
            "https://$host/manhua/serial/",
            parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter.EMPTY),
        )
        assertEquals(
            "https://$host/manhua/serial/2.html",
            parser.buildListUrl(2, SortOrder.UPDATED, ContentListFilter.EMPTY),
        )
        assertEquals(
            "https://$host/manhua/finish/",
            parser.buildListUrl(
                1,
                SortOrder.UPDATED,
                ContentListFilter(states = setOf(ContentState.FINISHED)),
            ),
        )
        assertEquals(
            "https://$host/manhua/serial/",
            parser.buildListUrl(
                1,
                SortOrder.UPDATED,
                ContentListFilter(states = setOf(ContentState.ONGOING)),
            ),
        )
        assertEquals(
            "https://$host/manhua/japan/",
            parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter(tags = setOf(japan))),
        )
        assertEquals(
            "https://$host/manhua/japan/2.html",
            parser.buildListUrl(2, SortOrder.UPDATED, ContentListFilter(tags = setOf(japan))),
        )
        assertEquals(
            "https://$host/manhua/node/2/",
            parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter(tags = setOf(shonen))),
        )
        assertEquals(
            "https://$host/manhua/node/2/2.html",
            parser.buildListUrl(2, SortOrder.UPDATED, ContentListFilter(tags = setOf(shonen))),
        )
        assertEquals(
            "https://$host/manhua/class/32/",
            parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter(tags = setOf(action))),
        )
        assertEquals(
            "https://$host/manhua/class/32/2.html",
            parser.buildListUrl(2, SortOrder.UPDATED, ContentListFilter(tags = setOf(action))),
        )
        assertEquals(
            "https://$host/manhua/so/%E7%81%AB%E5%BD%B1/",
            parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter(query = "火影")),
        )
        assertEquals(
            "https://$host/manhua/so/%E7%81%AB%E5%BD%B1/2.html",
            parser.buildListUrl(2, SortOrder.UPDATED, ContentListFilter(query = "火影")),
        )
        assertEquals(
            "https://$host/manhua/so/%E7%81%AB%20%E5%BD%B1/",
            parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter(query = " 火 影 ")),
        )
        // 站点不允许关键词和筛选组合，带关键词时优先使用搜索地址。
        assertEquals(
            "https://$host/manhua/so/%E7%81%AB%E5%BD%B1/",
            parser.buildListUrl(
                1,
                SortOrder.UPDATED,
                ContentListFilter(query = "火影", tags = setOf(japan)),
            ),
        )
        assertEquals(
            "https://$host/manhua/chapter/5316/145423/all.html",
            parser.buildChapterAllPagesUrl("/manhua/chapter/5316/145423/"),
        )
        assertEquals(
            "https://$host/manhua/chapter/5316/145423/all.html",
            parser.buildChapterAllPagesUrl("/manhua/chapter/5316/145423/1.html"),
        )
        assertEquals(
            "https://$host/manhua/chapter/5316/145423/all.html",
            parser.buildChapterAllPagesUrl("https://$host/manhua/chapter/5316/145423/all.html"),
        )
    }

    @Test
    fun `parses list pages, field data, filters and rejects out of bounds pages`() = runBlocking {
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                "https://$host/manhua/serial/" to "dongmanla/list_page1.html",
                "https://$host/manhua/serial/2.html" to "dongmanla/list_page2.html",
                "https://$host/manhua/serial/99999.html" to "dongmanla/list_oob.html",
                "https://$host/manhua/finish/" to "dongmanla/list_page1.html",
                "https://$host/manhua/node/2/" to "dongmanla/list_page1.html",
                "https://$host/manhua/node/2/2.html" to "dongmanla/list_without_pager.html",
                "https://$host/manhua/japan/2.html" to "dongmanla/list_page2.html",
                "https://$host/manhua/class/32/" to "dongmanla/list_page1.html",
                "https://$host/manhua/class/32/2.html" to "dongmanla/list_page2.html",
                "https://$host/manhua/guochan/" to "dongmanla/list_empty.html",
                "https://$host/manhua/hanguo/" to "dongmanla/list_broken.html",
            ),
        )
        val parser = DongmanLa(context)

        val page1 = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(listOf("火影忍者", "满分转学生盯上我"), page1.map { it.title })
        val first = page1[0]
        assertEquals(parser.generateUid("/manhua/detail/5316/"), first.id)
        assertEquals("/manhua/detail/5316/", first.url)
        assertEquals("https://$host/manhua/detail/5316/", first.publicUrl)
        assertEquals(
            "https://img.dongman.la/uploads/manhua/2015/05/04/554728988d989.jpg?v=20261016b",
            first.coverUrl,
        )
        assertEquals(ContentState.FINISHED, first.state)
        assertEquals(setOf("岸本齐史"), first.authors)
        assertEquals(setOf("热血", "冒险", "少年"), first.tags.map { it.title }.toSet())
        assertEquals(listOf("class:32", "class:14", "class:49"), first.tags.map { it.key })
        assertEquals("火影忍者漫画，从小身上封印着邪恶的九尾妖狐。", first.description)
        assertEquals(RATING_UNKNOWN, first.rating)
        assertNull(first.contentRating)
        assertEquals(ContentParserSource.DONGMANLA, first.source)

        val second = page1[1]
        assertEquals(ContentState.ONGOING, second.state)
        assertEquals(setOf("WCEDD"), second.authors)
        assertEquals(setOf("耽美", "百合", "纯爱", "校园", "搞笑"), second.tags.map { it.title }.toSet())
        assertEquals(
            listOf("class:27", "class:38", "class:94", "class:18", "class:25"),
            second.tags.map { it.key },
        )
        assertEquals("第一名，这次又是。", second.description)

        val page2 = parser.getListPage(2, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(listOf("据说要成为本命的儿媳妇"), page2.map { it.title })
        assertTrue(context.requests.contains("https://$host/manhua/serial/2.html"))

        val oob = parser.getListPage(99999, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertTrue(oob.isEmpty(), "越界页即使保留卡片也必须先按分页器总页数返回空列表")
        assertTrue(context.requests.contains("https://$host/manhua/serial/99999.html"))

        val finished = parser.getListPage(
            1,
            SortOrder.UPDATED,
            ContentListFilter(states = setOf(ContentState.FINISHED)),
        )
        assertEquals(page1.map { it.title }, finished.map { it.title })
        assertTrue(context.requests.contains("https://$host/manhua/finish/"))

        val genre = parser.getListPage(
            1,
            SortOrder.UPDATED,
            ContentListFilter(tags = setOf(ContentTag("少年热血", "node:2", ContentParserSource.DONGMANLA))),
        )
        assertEquals(page1.map { it.title }, genre.map { it.title })
        assertTrue(context.requests.contains("https://$host/manhua/node/2/"))

        val genrePage2 = parser.getListPage(
            2,
            SortOrder.UPDATED,
            ContentListFilter(tags = setOf(ContentTag("少年热血", "node:2", ContentParserSource.DONGMANLA))),
        )
        assertTrue(genrePage2.isEmpty(), "分页器缺失时第 2 页不能重复返回第 1 页卡片")
        assertTrue(context.requests.contains("https://$host/manhua/node/2/2.html"))

        val regionPage2 = parser.getListPage(
            2,
            SortOrder.UPDATED,
            ContentListFilter(tags = setOf(ContentTag("日本", "region:japan", ContentParserSource.DONGMANLA))),
        )
        assertEquals(listOf("据说要成为本命的儿媳妇"), regionPage2.map { it.title })
        assertTrue(context.requests.contains("https://$host/manhua/japan/2.html"))

        val classTag = ContentTag("热血", "class:32", ContentParserSource.DONGMANLA)
        val classPage1 = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(tags = setOf(classTag)))
        assertEquals(page1.map { it.title }, classPage1.map { it.title })
        assertTrue(context.requests.contains("https://$host/manhua/class/32/"))
        val classPage2 = parser.getListPage(2, SortOrder.UPDATED, ContentListFilter(tags = setOf(classTag)))
        assertEquals(listOf("据说要成为本命的儿媳妇"), classPage2.map { it.title })
        assertTrue(context.requests.contains("https://$host/manhua/class/32/2.html"))

        val mappingDoc = Jsoup.parse(
            """
            <main>
                <a href="/manhua/class/32/">热血</a>
                <ul>
                    <li>
                        <h2><a href="/manhua/detail/90002/">标签映射</a></h2>
                        <div>标签：日本,少年热血,热血</div>
                    </li>
                </ul>
            </main>
            """.trimIndent(),
        )
        val mappedTags = parser.parseList(mappingDoc, "https://$host/manhua/serial/")
            .single()
            .tags
            .map { it.key }
        assertEquals(listOf("region:japan", "node:2", "class:32"), mappedTags)

        val empty = parser.getListPage(
            1,
            SortOrder.UPDATED,
            ContentListFilter(tags = setOf(ContentTag("国产", "region:guochan", ContentParserSource.DONGMANLA))),
        )
        assertTrue(empty.isEmpty(), "正常空态应返回空列表而不是结构异常")
        assertTrue(context.requests.contains("https://$host/manhua/guochan/"))

        val brokenUrl = "https://$host/manhua/hanguo/"
        val broken = runCatching {
            parser.getListPage(
                1,
                SortOrder.UPDATED,
                ContentListFilter(tags = setOf(ContentTag("韩国", "region:hanguo", ContentParserSource.DONGMANLA))),
            )
        }.exceptionOrNull()
        assertTrue(broken is ParseException, "页面结构彻底失效时应抛出 ParseException")
        assertTrue(broken?.message.orEmpty().contains(brokenUrl))
    }

    @Test
    fun `content ids stay stable when domain is changed`() = runBlocking {
        val mirror = "mirror.dongman.example"
        val originalParser = DongmanLa(
            OfflineContentLoaderContext(
                fixtures = mapOf("https://$host/manhua/serial/" to "dongmanla/list_page1.html"),
            ),
        )
        val mirrorParser = DongmanLa(
            OfflineContentLoaderContext(
                fixtures = mapOf("https://$mirror/manhua/serial/" to "dongmanla/list_page1.html"),
            ),
        )
        (mirrorParser.config as SourceConfigMock).set(mirrorParser.configKeyDomain, mirror)

        val original = originalParser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)
        val mirrored = mirrorParser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(original.map { it.id }, mirrored.map { it.id })
        assertEquals(original.map { it.url }, mirrored.map { it.url })
        assertEquals(
            "https://$mirror/manhua/detail/5316/",
            mirrored.first().publicUrl,
        )
    }

    @Test
    fun `search keeps real hits and discards fuzzy fallback recommendations`() = runBlocking {
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                "https://$host/manhua/so/%E7%81%AB%E5%BD%B1/" to "dongmanla/search_hit.html",
                "https://$host/manhua/so/%E7%81%AB%E5%BD%B1/2.html" to "dongmanla/search_hit.html",
                "https://$host/manhua/so/zzqxjvkwp/" to "dongmanla/search_ascii_garbage.html",
                "https://$host/manhua/so/%E4%B8%8D%E5%AD%98%E5%9C%A8%E7%9A%84%E6%BC%AB%E7%94%BBxyz123/" to
                    "dongmanla/search_cn_garbage.html",
            ),
        )
        val parser = DongmanLa(context)

        val hits = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "火影"))
        assertEquals(
            listOf("火影忍者特典", "火影同人四格", "火影忍者", "火影忍者-者之书"),
            hits.map { it.title },
        )
        assertFalse(hits.any { it.title == "小樱秘传" }, "不含关键词的模糊推荐必须过滤")

        val searchPage2 = parser.getListPage(2, SortOrder.UPDATED, ContentListFilter(query = "火影"))
        assertTrue(searchPage2.isEmpty(), "搜索页超过分页器总页数应返回空列表")

        val asciiGarbage = parser.getListPage(
            1,
            SortOrder.UPDATED,
            ContentListFilter(query = "zzqxjvkwp"),
        )
        assertTrue(asciiGarbage.isEmpty())

        val chineseGarbage = parser.getListPage(
            1,
            SortOrder.UPDATED,
            ContentListFilter(query = "不存在的漫画xyz123"),
        )
        assertTrue(chineseGarbage.isEmpty(), "中文垃圾词返回的随机推荐卡必须全部过滤")

        val suffixQueryHits = parser.filterSearchResults(hits, "火影忍者漫画")
        assertEquals(
            listOf("火影忍者特典", "火影忍者", "火影忍者-者之书"),
            suffixQueryHits.map { it.title },
        )
        assertTrue(parser.filterSearchResults(hits, "漫").isEmpty(), "短词不能因拼接站点后缀而误命中")
        assertTrue(parser.filterSearchResults(hits, "画").isEmpty(), "短词不能因拼接站点后缀而误命中")
        assertEquals(hits.map { it.title }, parser.filterSearchResults(hits, "火・影！").map { it.title })
        assertEquals(hits.map { it.title }, parser.filterSearchResults(hits, "火影漫画").map { it.title })
        val fate = hits.first().copy(title = "Fate/stay night")
        assertEquals(
            listOf(fate),
            parser.filterSearchResults(listOf(fate), "ＦＡＴＥ"),
            "全半角与标点归一化后应命中标题",
        )
    }

    @Test
    fun `parses details and reverses chapters into oldest first order`() = runBlocking {
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                "https://$host/manhua/serial/" to "dongmanla/list_page1.html",
                "https://$host/manhua/detail/5316/" to "dongmanla/detail.html",
            ),
        )
        val parser = DongmanLa(context)
        val item = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)
            .first { it.title == "火影忍者" }
        val details = parser.getDetails(item)

        assertEquals(item.id, details.id)
        assertEquals(item.url, details.url)
        assertEquals(item.publicUrl, details.publicUrl)
        assertEquals(ContentParserSource.DONGMANLA, details.source)
        assertEquals("火影忍者", details.title)
        assertEquals(
            "https://img.dongman.la/uploads/manhua/2015/05/04/554728988d989.jpg?v=20261016b",
            details.coverUrl,
        )
        assertEquals(details.coverUrl, details.largeCoverUrl)
        assertEquals(ContentState.FINISHED, details.state)
        assertEquals(setOf("岸本齐史"), details.authors)
        assertEquals(
            mapOf(
                "node:2" to "少年热血",
                "class:32" to "热血",
                "class:14" to "冒险",
                "class:49" to "少年",
            ),
            details.tags.associate { it.key to it.title },
        )
        assertTrue(details.tags.all { it.source == ContentParserSource.DONGMANLA })
        assertEquals("火影忍者漫画，从小身上封印着邪恶的九尾妖狐。", details.description)

        val chapters = requireNotNull(details.chapters)
        assertEquals(3, chapters.size)
        assertEquals(listOf("第1话", "第709话", "第710话"), chapters.map { it.title })
        assertEquals(listOf(1f, 709f, 710f), chapters.map { it.number })
        assertEquals(
            listOf(
                "/manhua/chapter/5316/46055/",
                "/manhua/chapter/5316/145280/",
                "/manhua/chapter/5316/145423/",
            ),
            chapters.map { it.url },
        )
        assertEquals(chapters.map { parser.generateUid(it.url) }, chapters.map { it.id })
        assertTrue(chapters.all { it.uploadDate == 0L && it.volume == 0 && it.scanlator == null && it.branch == null })
        assertTrue(chapters.all { it.source == ContentParserSource.DONGMANLA })
        assertEquals(1f, parser.parseChapterNumber("全一话", 1))
        assertTrue(context.requests.contains("https://$host/manhua/detail/5316/"))
    }

    @Test
    fun `reads all pages and excludes same cdn cover and recommendation images`() = runBlocking {
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                "https://$host/manhua/serial/" to "dongmanla/list_page1.html",
                "https://$host/manhua/detail/5316/" to "dongmanla/detail.html",
                "https://$host/manhua/chapter/5316/46055/all.html" to "dongmanla/chapter_all.html",
            ),
        )
        val parser = DongmanLa(context)
        val item = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)
            .first { it.title == "火影忍者" }
        val chapter = requireNotNull(parser.getDetails(item).chapters).first()

        val pages = parser.getPages(chapter)
        assertEquals(
            listOf(
                "https://img.dongman.la/h/hyrz/1/0001.png?v=20261016b",
                "https://img.dongman.la/h/hyrz/1/0002.png?v=20261016b",
                "https://img.dongman.la/h/hyrz/1/0003.jpg?v=20261016b",
            ),
            pages.map { it.url },
        )
        assertFalse(pages.any { it.url.contains("/uploads/") }, "同 CDN 封面和推荐图必须排除")
        assertEquals(3, pages.map { it.id }.toSet().size)
        assertTrue(pages.all { it.preview == null && it.source == ContentParserSource.DONGMANLA })
        assertTrue(
            pages.all {
                it.headers?.get("Referer") == "https://$host/" &&
                    it.headers?.get("User-Agent") == UserAgents.CHROME_DESKTOP
            },
        )
        assertTrue(context.requests.contains("https://$host/manhua/chapter/5316/46055/all.html"))
    }

    @Test
    fun `throws parse exceptions with url when critical structures are missing`() {
        val parser = DongmanLa(OfflineContentLoaderContext())
        val detailUrl = "https://$host/manhua/detail/404/"
        val manga = Content(
            id = 1L,
            title = "缺失结构",
            altTitles = emptySet(),
            url = "/manhua/detail/404/",
            publicUrl = detailUrl,
            rating = RATING_UNKNOWN,
            contentRating = null,
            coverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = ContentParserSource.DONGMANLA,
        )

        val missingPanel = assertThrows(ParseException::class.java) {
            parser.parseDetails(Jsoup.parse("<html><body><main>404</main></body></html>"), manga, detailUrl)
        }
        assertTrue(missingPanel.message.orEmpty().contains(detailUrl))

        val noChapters = assertThrows(ParseException::class.java) {
            parser.parseDetails(
                Jsoup.parse(
                    """
                    <article class="detail-panel">
                        <h1 itemprop="name">无章节</h1>
                        <div class="detail-cover"><img src="https://img.dongman.la/uploads/manhua/cover/x.jpg"></div>
                    </article>
                    """.trimIndent(),
                ),
                manga,
                detailUrl,
            )
        }
        assertTrue(noChapters.message.orEmpty().contains(detailUrl))

        val readingUrl = "https://$host/manhua/chapter/5316/46055/all.html"
        val noMainHtml = Jsoup.parse(
            "<html><body><main><img src=\"https://img.dongman.la/h/hyrz/1/0001.png\"></main></body></html>",
        )
        val missingReader = assertThrows(ParseException::class.java) {
            parser.parseReadingImages(noMainHtml, readingUrl)
        }
        assertTrue(missingReader.message.orEmpty().contains(readingUrl))

        val missingGallery = assertThrows(ParseException::class.java) {
            parser.parseReadingImages(
                Jsoup.parse(
                    """
                    <main data-reading>
                        <img class="reader-img" src="https://img.dongman.la/h/hyrz/1/0001.png">
                    </main>
                    """.trimIndent(),
                ),
                readingUrl,
            )
        }
        assertTrue(missingGallery.message.orEmpty().contains(readingUrl))

        val onlyCover = assertThrows(ParseException::class.java) {
            parser.parseReadingImages(
                Jsoup.parse(
                    """
                    <main data-reading data-cover="https://img.dongman.la/uploads/manhua/cover/x.jpg">
                        <div class="flex flex-col items-center">
                            <img class="reader-img" src="https://img.dongman.la/uploads/manhua/cover/x.jpg">
                        </div>
                    </main>
                    """.trimIndent(),
                ),
                readingUrl,
            )
        }
        assertTrue(onlyCover.message.orEmpty().contains(readingUrl))

        val keptUploads = parser.parseReadingImages(
            Jsoup.parse(
                """
                <main data-reading data-cover="https://img.dongman.la/uploads/manhua/cover/x.jpg?v=1">
                    <div class="flex flex-col items-center">
                        <img class="reader-img" src="https://img.dongman.la/uploads/manhua/cover/x.jpg?v=2">
                        <img class="reader-img" src="https://img.dongman.la/uploads/manhua/page/001.png">
                        <section class="similar-comics">
                            <img class="reader-img" src="https://img.dongman.la/h/hyrz/recommend.png">
                        </section>
                    </div>
                </main>
                """.trimIndent(),
            ),
            readingUrl,
        )
        assertEquals(listOf("https://img.dongman.la/uploads/manhua/page/001.png"), keptUploads)
    }
}
