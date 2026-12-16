@file:OptIn(org.skepsun.kototoro.parsers.InternalParsersApi::class)

package org.skepsun.kototoro.parsers.site.zh

import okhttp3.Headers
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.InternalParsersApi
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentListFilterCapabilities
import org.skepsun.kototoro.parsers.model.ContentListFilterOptions
import org.skepsun.kototoro.parsers.model.ContentPage
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentTagGroup
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.attrOrNull
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.toRelativeUrl
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.util.EnumSet

/**
 * 大人漫画（drmh3.com），繁体/简体混合的成人漫画聚合站。
 *
 * 站点协议（2026-12 实机核对）：
 * - 列表：分类页 `/comics-catalog/{分类}/ob/{time|hits}/st/{all|serialized|completed}`，
 *   从第 2 页起追加 `/page/{n}`，每页 24 条。分类为 `all`、`韩漫`、`日漫`、`真人`、`3D漫画`；
 *   中文分类需按路径段百分号编码。排序只有按时间 `time` 与按阅读 `hits`。
 *   未加筛选、默认排序的第 1 页走站点更新流 `/latest-comics`（其余页面统一走分类分页）；
 *   该流一次输出约 80+ 条且前 24 条与分类第 1 页一致，为避免后续分页重复只取 [pageSize] 条。
 * - 搜索：首屏 `/cata.php?key={关键词}`，第 2 页起 `/comics-searching/{关键词}/page/{n}`。
 *   关键词拼成路径段时把空格编码为 `%20`。搜索页与分类页共用 `ul.hl-vod-list > li.hl-list-item`
 *   卡片结构；查无结果时站点仍返回 200，空列表就是空结果，不能回退到推荐卡。
 * - 详情：`/comics-reading/{id}.html`。标题 `h1.hl-dc-title`（站点闭合标签有误，交 JSoup 容错），
 *   封面 `.hl-dc-pic span.hl-item-thumb[data-original]`，信息行是 `li` 里 `em.hl-text-muted` 标签；
 *   分类标签同时给出 `/comics-catalog/{分类}` 与 `/comics-searching/{分类}` 两个链接，按文本去重。
 *   目录 `#hl-plays-list` 已是第 1 话到最新话的阅读顺序，无需反转；标题完整文本在 `a[title]`。
 * - 阅读：`/comics-reading/{bookId}/{token}.html`。正文图片在 `#conch-content .hl-rb-vod img`，
 *   懒加载真图在 `data-original`，兼容 `data-src` 与 `src`；图床在独立域名，不需要额外 Referer。
 * - 登录：站点目前没有可用的账号登录入口（收藏按钮只触发前端提示），无会员/付费章节体系。
 */
@ContentSourceParser("DRMH3", "大人漫画", "zh", type = ContentType.HENTAI_MANGA)
internal class Drmh3(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.DRMH3, pageSize = PAGE_SIZE, searchPageSize = PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("drmh3.com", "drmh8.org")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(SortOrder.UPDATED, SortOrder.POPULARITY)

    override val defaultSortOrder: SortOrder = SortOrder.UPDATED

    private val categoryTags = CATEGORIES.map { ContentTag(it, it, source) }

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            // 分类是单个路径段，多选没有对应路由；站点一次只认一个状态
            isMultipleTagsSupported = false,
            isSearchSupported = true,
            // 搜索 URL 只接受关键词与页码，分类筛选无法与搜索组合
            isSearchWithFiltersSupported = false,
        )

    override suspend fun getFilterOptions(): ContentListFilterOptions = ContentListFilterOptions(
        availableTags = categoryTags.toSet(),
        tagGroups = listOf(
            ContentTagGroup(
                title = "分类",
                tags = categoryTags.toSet(),
                isExclusive = true,
            ),
        ),
        availableStates = EnumSet.of(ContentState.ONGOING, ContentState.FINISHED),
        availableContentRating = EnumSet.of(ContentRating.ADULT),
        availableContentTypes = EnumSet.of(ContentType.HENTAI_MANGA),
    )

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
        .add("Referer", "${baseUrl()}/")
        .add("Accept-Language", "zh-CN,zh;q=0.9")
        .build()

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val query = filter.query?.trim().orEmpty()
        val isSearch = query.isNotEmpty()
        val url = if (isSearch) {
            searchUrl(query, page)
        } else {
            buildListUrl(page, order, filter)
        }
        val response = webClient.httpGet(url, getRequestHeaders())
        val items = parseList(response.parseHtml(), page)
        // /latest-comics 是固定内容流，返回条数对齐分页大小，避免后续分类分页与第一页重叠
        return if (!isSearch && url == latestUrl()) items.take(pageSize) else items
    }

    internal fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val category = filter.tags.firstOrNull()
            ?.key
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: ALL_CATEGORY
        val sort = when (order) {
            SortOrder.POPULARITY, SortOrder.POPULARITY_ASC, SortOrder.POPULARITY_WEEK -> SORT_HITS
            else -> SORT_TIME
        }
        val status = when {
            filter.states.size != 1 -> STATUS_ALL
            filter.states.first() == ContentState.FINISHED -> STATUS_COMPLETED
            filter.states.first() == ContentState.ONGOING -> STATUS_SERIALIZED
            else -> STATUS_ALL
        }
        if (page <= 1 && category == ALL_CATEGORY && sort == SORT_TIME && status == STATUS_ALL) {
            return latestUrl()
        }
        val path = "${baseUrl()}/comics-catalog/${category.toPathSegment()}/ob/$sort/st/$status"
        return if (page <= 1) path else "$path/page/$page"
    }

    internal fun searchUrl(query: String, page: Int): String {
        if (page <= 1) {
            return "${baseUrl()}/cata.php?key=${query.urlEncoded()}"
        }
        return "${baseUrl()}/comics-searching/${query.toPathSegment()}/page/$page"
    }

    internal fun parseList(document: Document, requestedPage: Int = 1): List<Content> {
        // 越界页站点可能仍返回 200 并带有卡片；先按分页头收敛为空，避免无限翻页
        val pageInfo = parsePageInfo(document)
        if (pageInfo != null) {
            val (currentPage, totalPages) = pageInfo
            if (currentPage > totalPages || requestedPage > totalPages) {
                return emptyList()
            }
        }
        val list = document.selectFirst("ul.hl-vod-list")
            ?: throw ParseException("大人漫画：列表页缺少漫画列表", listErrorUrl(document))
        return list.select("li.hl-list-item")
            .mapNotNull { parseListItem(it) }
            .distinctBy(Content::id)
    }

    private fun parseListItem(item: Element): Content? {
        val path = item.select("a[href]")
            .asSequence()
            .mapNotNull { DETAIL_PATH_REGEX.find(it.attr("href"))?.value }
            .firstOrNull()
            ?: return null
        val title = item.selectFirst(".hl-item-title")?.text()?.trim().orEmpty()
            .ifEmpty { item.selectFirst("a[title]")?.attr("title")?.trim().orEmpty() }
        if (title.isEmpty()) return null
        val cover = resolveCover(item)
        return Content(
            id = generateUid(path),
            title = title,
            altTitles = emptySet(),
            url = path,
            publicUrl = path.toAbsoluteUrl(baseHost()),
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = cover,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = source,
        )
    }

    override suspend fun getDetails(manga: Content): Content {
        val response = webClient.httpGet(manga.url.toAbsoluteUrl(baseHost()), getRequestHeaders())
        return parseDetails(response.parseHtml(), manga)
    }

    internal fun parseDetails(document: Document, manga: Content): Content {
        val url = manga.url.toAbsoluteUrl(baseHost())
        val infoRoot = document.selectFirst(".hl-dc-content")
            ?: throw ParseException("大人漫画：详情页缺少信息区", url)
        val title = infoRoot.selectFirst("h1.hl-dc-title")
            ?: document.selectFirst(".hl-dc-title")
        val parsedTitle = title?.text()?.trim()?.trim('《', '》')?.trim().orEmpty()
        if (parsedTitle.isEmpty()) {
            throw ParseException("大人漫画：详情页缺少标题", url)
        }
        val cover = resolveCover(document)
            ?: throw ParseException("大人漫画：详情页缺少封面", url)
        val rows = infoRoot.select("li")
        val state = parseState(
            findInfoRow(rows, "状态")?.selectFirst("span.hl-text-conch")?.text()?.trim()
                ?: document.selectFirst(".hl-pic-tag span.state")?.text()?.trim(),
        )
        val tags = parseTags(document, rows)
        val authors = findInfoRow(rows, "作者")
            ?.select("a")
            ?.mapNotNull { it.text().trim().takeIf(String::isNotEmpty) }
            ?.toSet()
            .orEmpty()
        val description = parseDescription(document)
        val rating = parseRating(document) ?: manga.rating

        return manga.copy(
            title = parsedTitle,
            coverUrl = cover,
            largeCoverUrl = cover,
            description = description?.takeIf(String::isNotEmpty) ?: manga.description,
            tags = tags.ifEmpty { manga.tags },
            authors = authors.ifEmpty { manga.authors },
            state = state ?: manga.state,
            rating = rating,
            contentRating = ContentRating.ADULT,
            chapters = parseChapters(document, manga),
        )
    }

    private fun parseTags(document: Document, rows: List<Element>): Set<ContentTag> {
        val fromRow = findInfoRow(rows, "分类")?.select("a.detail-tags-item").orEmpty()
        val elements = fromRow.ifEmpty { document.select("a.detail-tags-item") }
        return elements.asSequence()
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .mapTo(linkedSetOf()) { ContentTag(it, it, source) }
    }

    private fun parseDescription(document: Document): String? {
        val blurb = document.selectFirst("li.blurb") ?: return null
        return blurb.text()
            .trim()
            .replaceFirst(DESCRIPTION_PREFIX, "")
            .trim()
            .takeIf { it.isNotEmpty() }
    }

    private fun parseRating(document: Document): Float? {
        val raw = document.selectFirst(".rating-sm[data-score]")?.attrOrNull("data-score")
            ?: document.selectFirst(".hl-score-nums span")?.text()?.trim()
        val score = raw?.toFloatOrNull() ?: return null
        if (score <= 0f) return null
        return (score / 10f).coerceIn(0f, 1f)
    }

    private fun findInfoRow(rows: List<Element>, label: String): Element? = rows.firstOrNull { li ->
        val rowLabel = li.selectFirst("em.hl-text-muted")
            ?.text()
            ?.trim()
            ?.trimEnd('：', ':')
            ?.trim()
        rowLabel == label
    }

    internal fun parseChapters(document: Document, manga: Content): List<ContentChapter> {
        val url = manga.url.toAbsoluteUrl(baseHost())
        val container = document.selectFirst("#hl-plays-list")
            ?: throw ParseException("大人漫画：详情页缺少章节列表", url)
        val bookId = DETAIL_ID_REGEX.find(manga.url)?.groupValues?.get(1)
        return container.select("a[href]")
            .mapIndexedNotNull { _, anchor ->
                val href = anchor.attr("href").trim()
                val match = CHAPTER_PATH_REGEX.matchEntire(href) ?: return@mapIndexedNotNull null
                if (bookId != null && match.groupValues[1] != bookId) return@mapIndexedNotNull null
                val chapterTitle = anchor.attr("title").trim().ifEmpty { anchor.text().trim() }
                if (chapterTitle.isEmpty()) return@mapIndexedNotNull null
                val path = match.value
                ContentChapter(
                    id = generateUid(path),
                    title = chapterTitle,
                    number = CHAPTER_NUMBER_REGEX.find(chapterTitle)?.groupValues?.get(1)?.toFloatOrNull() ?: 0f,
                    volume = 0,
                    url = path,
                    scanlator = null,
                    uploadDate = 0,
                    branch = null,
                    source = source,
                )
            }
            .distinctBy(ContentChapter::id)
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val response = webClient.httpGet(chapter.url.toAbsoluteUrl(baseHost()), getRequestHeaders())
        return parsePages(response.parseHtml(), chapter)
    }

    internal fun parsePages(document: Document, chapter: ContentChapter): List<ContentPage> {
        val url = chapter.url.toAbsoluteUrl(baseHost())
        val container = document.selectFirst("#conch-content .hl-rb-vod")
            ?: throw ParseException("大人漫画：阅读页缺少内容区", url)
        val chapterKey = chapter.url.toRelativeUrl(baseHost())
        val pages = container.select("img").mapIndexedNotNull { index, img ->
            val src = resolveImage(img) ?: return@mapIndexedNotNull null
            ContentPage(
                id = generateUid("$chapterKey:$index"),
                url = src,
                preview = src,
                source = source,
            )
        }
        if (pages.isEmpty()) {
            throw ParseException("大人漫画：阅读页缺少图片", url)
        }
        return pages
    }

    override suspend fun getPageUrl(page: ContentPage): String = page.url

    private fun resolveCover(scope: Element): String? {
        val candidates = listOfNotNull(
            scope.selectFirst(".hl-dc-pic [data-original]")?.attrOrNull("data-original"),
            scope.selectFirst("span.hl-item-thumb[data-original]")?.attrOrNull("data-original"),
            scope.selectFirst("img[data-original]")?.attrOrNull("data-original"),
            scope.selectFirst("a.hl-item-thumb[data-original]")?.attrOrNull("data-original"),
            scope.selectFirst("img[data-src]")?.attrOrNull("data-src"),
            scope.selectFirst("img[src]")?.attrOrNull("src"),
        )
        return candidates.asSequence()
            .map { it.trim() }
            .firstOrNull(::isUsableImageUrl)
            ?.toAbsoluteUrl(baseHost())
    }

    private fun resolveImage(img: Element): String? {
        val url = listOfNotNull(
            img.attrOrNull("data-original"),
            img.attrOrNull("data-src"),
            img.attrOrNull("src"),
        ).firstOrNull(::isUsableImageUrl)
            ?: return null
        val absolute = url.toAbsoluteUrl(baseHost())
        return absolute.takeUnless { it.contains(YANDEX_HOST, ignoreCase = true) }
    }

    private fun isUsableImageUrl(url: String): Boolean {
        val value = url.trim()
        if (value.isEmpty()) return false
        return !value.startsWith("data:", ignoreCase = true) &&
            !value.startsWith("javascript:", ignoreCase = true) &&
            !value.startsWith("about:", ignoreCase = true)
    }

    private fun parsePageInfo(document: Document): Pair<Int, Int>? {
        val text = document.selectFirst(".hl-page-total")?.text() ?: return null
        val match = PAGE_TOTAL_REGEX.find(text) ?: return null
        val current = match.groupValues[1].toIntOrNull() ?: return null
        val total = match.groupValues[2].toIntOrNull() ?: return null
        return current to total
    }

    private fun parseState(text: String?): ContentState? {
        val value = text?.trim().orEmpty()
        return when {
            value.isEmpty() -> null
            value.contains("完结") -> ContentState.FINISHED
            value.contains("连载") || value.contains("更新") -> ContentState.ONGOING
            else -> null
        }
    }

    private fun listErrorUrl(document: Document): String =
        document.location().takeIf { it.isNotBlank() } ?: baseUrl()

    private fun baseHost(): String = config[configKeyDomain].trim().removeSuffix("/")

    private fun baseUrl(): String = "https://${baseHost()}"

    private fun latestUrl(): String = "${baseUrl()}/latest-comics"

    /** 分类与关键词都可能含中文，作为路径段时把空格编码为 `%20`。 */
    private fun String.toPathSegment(): String = urlEncoded().replace("+", "%20")

    private companion object {
        private const val PAGE_SIZE = 24
        private const val ALL_CATEGORY = "all"
        private const val SORT_TIME = "time"
        private const val SORT_HITS = "hits"
        private const val STATUS_ALL = "all"
        private const val STATUS_SERIALIZED = "serialized"
        private const val STATUS_COMPLETED = "completed"
        private const val YANDEX_HOST = "mc.yandex.ru"
        private val CATEGORIES = listOf("韩漫", "日漫", "真人", "3D漫画")
        private val DETAIL_PATH_REGEX = Regex("""/comics-reading/\d+\.html""")
        private val DETAIL_ID_REGEX = Regex("""/comics-reading/(\d+)\.html""")
        private val CHAPTER_PATH_REGEX = Regex("""/comics-reading/(\d+)/[A-Za-z0-9_-]+\.html""")
        private val CHAPTER_NUMBER_REGEX = Regex("""第\s*(\d+(?:\.\d+)?)\s*[话話]""")
        private val PAGE_TOTAL_REGEX = Regex("""(\d+)\s*/\s*(\d+)\s*页?""")
        private val DESCRIPTION_PREFIX = Regex("""^简介[:：]\s*""")
    }
}
