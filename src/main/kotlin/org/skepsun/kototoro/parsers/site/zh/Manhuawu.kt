@file:OptIn(InternalParsersApi::class)

package org.skepsun.kototoro.parsers.site.zh

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.util.EnumSet

/**
 * 漫画屋（www.mhua5.com）—— 服务端渲染的中文漫画站（Mccms comic）。
 *
 * 站点协议（2026-12 实测）：
 * - 首页：`GET /`。公开导航中的总分类页在 Cloudflare 前置下只对爬虫/无头请求返回 403，因此首页只解析
 *   4 个真实可用的内容栏目：精选（`div.in-sec-wr.in-fine`）、上升最快（标题链接指向 `/custom/ascension`）、
 *   完结大作（标题链接指向 `/category/finish/2`）与最近更新（`div.in-sec-update`）。其它推荐区块和侧栏
 *   排行榜不暴露；最近更新卡片的 `p.comic__feature` 是更新时间而不是简介，解析时过滤掉日期格式文本。
 * - 排序/榜单：`GET /index.php/custom/{update,hot,month,week,day,ascension,score,fav,reward,ticket}`。
 *   这些页面全部为固定单页，不提供有效分页；请求第 2 页直接返回空列表且不发请求。`/custom/top` 是
 *   多个榜单的聚合页，`/custom/pay` 当前为空页，均不作为列表入口。
 * - 标签筛选：首页栏目与榜单是站点唯一可稳定访问的筛选/栏目入口，按固定优先级取 `filter.tags` 中第一个
 *   匹配项；不支持多选与排除。分类、题材标签、状态筛选路径（`/category/...`、`/category/tags/{id}`、
 *   `/category/finish/{state}`）对请求返回 403，因此不在 `getFilterOptions()` 中声明；详情页也不生成
 *   `Content.tags`（`/category/tags/{id}` 无法路由，不能暴露不可筛选的 `tag:{id}` key）。传入任何未知
 *   筛选 key 时抛出带站点与 key 上下文的 [ParseException]，禁止静默回退到排序列表。
 * - 搜索：`GET /index.php/search/{keyword}`，第 2 页起为 `/index.php/search/{keyword}/{page}`，每页 30 条。
 *   无结果时站点仍返回 200，并在 `.cate-comic-list` 内给出 12 条无关推荐，解析必须先识别空态提示并返回空，
 *   不能把推荐卡当结果。总页数从搜索头 `搜索结果（N）` 计算（兜底取 `#Pagination a.end` 的末尾页码），
 *   页码超出总页数时返回空列表。作者搜索复用同一关键词搜索路径（站点按标题/作者匹配），`query` 优先于
 *   `author`，搜索不能与标签/排序组合。
 * - 详情：`GET /index.php/comic/{slug}`。标题、封面、作者、简介、状态与章节分别在
 *   `p.comic-title.j-comic-title`、`div.de-info__cover img`、`div.comic-author .name a`、
 *   `div.comic-intro p.intro-total`、`div.de-chapter .de-chapter__title span`（连载/完结）和
 *   `ul.chapter__list-box li.j-chapter-item`。章节列表按站点原顺序返回；`data-price`/`data-is_vip` 是
 *   整站的会员价格配置，不代表单章锁定。详情页的站点题材链接指向全站 403 的 `/category/tags/{id}`，
 *   无法作为筛选入口路由，因此 `parseDetails` 始终返回 `tags = emptySet()`，不暴露不可用标签。
 * - 阅读：`GET /index.php/chapter/{id}`。正文图片为 `img.lazy-read[data-original]`，实际图片托管在第三方
 *   漫画 CDN（如 s1.baozimh.com / s1.bzcdn.net），保留绝对地址；每页携带章节页 Referer 与配置的 UA。
 *   付费/VIP 章节不能按页面里的静态弹窗文案判断（免费页也带隐藏模板），而要看末尾 `readPic(mid, cid, vip,
 *   cion)` 的参数：任一大于 0 即抛 [ParseException] 拒绝，不返回预览图、不绕过付费墙；缺少该标记时也按
 *   结构异常失败，避免误把受限页面当免费章。任何 `img.lazy-read` 缺少有效图片地址都会抛错而不是静默丢页。
 * - 登录：站点有账号体系但公开列表、搜索、详情和免费章节无需登录即可访问；登录主要用于收藏、历史与购买。
 *   登录表单需要图形验证码，且 VIP/金币章节属于付费内容，按约定不实现登录、不绕过付费墙，也不声明
 *   auth provider。
 * - 域名：实测 `www.mhua5.com` 与 `mhua5.com` 为同一站点入口；图片/封面使用第三方域名，不做域名改写。
 */
@ContentSourceParser("MANHUAWU", "漫画屋", "zh", type = ContentType.MANGA)
internal class Manhuawu(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.MANHUAWU, pageSize = SEARCH_PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("www.mhua5.com", "mhua5.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.POPULARITY,
        SortOrder.POPULARITY_MONTH,
        SortOrder.POPULARITY_WEEK,
        SortOrder.POPULARITY_TODAY,
        SortOrder.RATING,
    )

    override val defaultSortOrder: SortOrder = SortOrder.UPDATED

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isMultipleTagsSupported = false,
            isTagsExclusionSupported = false,
            isSearchSupported = true,
            isSearchWithFiltersSupported = false,
            isYearSupported = false,
            isYearRangeSupported = false,
            isOriginalLocaleSupported = false,
            isAuthorSearchSupported = true,
        )

    override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
        .add("Accept-Language", "zh-CN,zh;q=0.9")
        .add("Referer", "${baseUrl()}/")
        .build()

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val homeTags = HOME_ENTRIES.map { ContentTag(it.title, it.key, source) }.toSet()
        val rankTags = RANK_ENTRIES.map { ContentTag(it.title, it.key, source) }.toSet()
        return ContentListFilterOptions(
            availableTags = homeTags + rankTags,
            tagGroups = listOf(
                ContentTagGroup("首页栏目", homeTags),
                ContentTagGroup("榜单", rankTags),
            ),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val keyword = searchKeyword(filter)
        val url = buildListUrl(page, order, filter) ?: return emptyList()
        val doc = fetchDocument(url)
        if (keyword != null) {
            return parseSearchPage(doc, url, page)
        }
        val entry = resolveFilterEntry(filter)
        return if (entry?.section != null) {
            parseHomeSection(doc, entry.section, url)
        } else {
            parseList(doc, url)
        }
    }

    override suspend fun getDetails(manga: Content): Content {
        val url = manga.url.toAbsoluteUrl(domain)
        val doc = fetchDocument(url)
        return parseDetails(doc, manga, url)
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val url = chapter.url.toAbsoluteUrl(domain)
        val doc = fetchDocument(url)
        return parsePages(doc, chapter, url)
    }

    internal fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String? {
        validateFilterTags(filter)
        val keyword = searchKeyword(filter)
        if (keyword != null) {
            return buildSearchUrl(keyword, page)
        }
        if (page > 1) {
            return null
        }
        val entry = resolveFilterEntry(filter)
        return baseUrl() + (entry?.path ?: sortPath(order))
    }

    internal fun buildSearchUrl(query: String, page: Int): String {
        val encoded = query.trim().urlEncoded().replace("+", "%20")
        val path = "/index.php/search/$encoded"
        return if (page <= 1) {
            baseUrl() + path
        } else {
            "${baseUrl()}$path/$page"
        }
    }

    internal fun parseList(doc: Document, url: String): List<Content> {
        val rankingCards = doc.select("div.top-list__box-item")
        val cards = if (rankingCards.isNotEmpty()) {
            rankingCards
        } else {
            doc.select("div.common-comic-item")
        }
        val items = cards.mapNotNull(::parseCard).distinctBy { it.id }
        if (items.isNotEmpty()) {
            return items
        }
        if (cards.isNotEmpty()) {
            throw ParseException("漫画屋：列表作品条目无法解析", url)
        }
        if (isListEmptyState(doc)) {
            return emptyList()
        }
        throw ParseException("漫画屋：列表页面结构无法识别", url)
    }

    internal fun parseSearchPage(doc: Document, url: String, page: Int): List<Content> {
        if (doc.selectFirst("#code-div") != null) {
            throw ParseException("漫画屋：搜索页要求官网验证", url)
        }
        val head = doc.selectFirst("div.search_head")
            ?: throw ParseException("漫画屋：搜索页缺少结果信息", url)
        val headText = head.text().trim()
        if (isEmptySearchHead(headText)) {
            return emptyList()
        }
        val total = SEARCH_TOTAL_REGEX.find(headText)?.groupValues?.get(1)?.toIntOrNull()
        if (total != null && total <= 0) {
            return emptyList()
        }
        val totalPages = total?.let { (it + SEARCH_PAGE_SIZE - 1) / SEARCH_PAGE_SIZE }
            ?: parsePagerLastPage(doc)
        if (page > totalPages) {
            return emptyList()
        }
        val scopedCards = doc.select("div.search-page-wr div.common-comic-item")
        val cards = if (scopedCards.isNotEmpty()) {
            scopedCards
        } else {
            doc.select("div.cate-comic-list div.common-comic-item")
        }
        val items = cards.mapNotNull(::parseCard).distinctBy { it.id }
        if (items.isNotEmpty()) {
            return items
        }
        if (cards.isNotEmpty()) {
            throw ParseException("漫画屋：搜索结果条目无法解析", url)
        }
        val hasListContainer = doc.selectFirst("div.search-page-wr div.cate-comic-list") != null ||
            doc.selectFirst("div.cate-comic-list") != null
        if (!hasListContainer) {
            throw ParseException("漫画屋：搜索页缺少结果列表", url)
        }
        return emptyList()
    }

    /**
     * 解析详情页并保留 `manga.id`。站点 `/category/tags/{id}` 全站 403、无法作为筛选入口路由，
     * 因此不解析详情页题材标签，`Content.tags` 始终为空集，避免暴露不可筛选的 `tag:{id}` key。
     */
    internal fun parseDetails(doc: Document, manga: Content, url: String): Content {
        if (doc.selectFirst("#code-div") != null) {
            throw ParseException("漫画屋：详情页要求官网验证", url)
        }
        val title = doc.selectFirst("p.comic-title.j-comic-title")
            ?.text()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: throw ParseException("漫画屋：详情页缺少作品标题", url)
        val cover = doc.selectFirst("div.de-info__cover")
            ?.let { extractImageUrl(it, baseUrl()) }
            ?: throw ParseException("漫画屋：详情页缺少封面", url)
        val authors = parseDetailAuthors(doc)
        val description = parseDetailDescription(doc)
        val state = parseDetailState(doc)
        val chapters = parseChapters(doc, url)
        return manga.copy(
            title = title,
            url = manga.url,
            publicUrl = manga.url.toAbsoluteUrl(domain),
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.SAFE,
            coverUrl = cover,
            largeCoverUrl = null,
            tags = emptySet(),
            state = state,
            authors = authors,
            description = description,
            chapters = chapters,
            source = source,
        )
    }

    internal fun parsePages(doc: Document, chapter: ContentChapter, url: String): List<ContentPage> {
        if (doc.selectFirst("#code-div") != null) {
            throw ParseException("漫画屋：阅读页要求官网验证", url)
        }
        val accessFlags = READ_PIC_REGEX.findAll(doc.html()).map { match ->
            match.groupValues[1].toIntOrNull() to match.groupValues[2].toIntOrNull()
        }.toList()
        if (accessFlags.isEmpty()) {
            throw ParseException("漫画屋：阅读页缺少章节解锁状态", url)
        }
        if (accessFlags.any { (vip, coin) -> (vip ?: 1) > 0 || (coin ?: 1) > 0 }) {
            throw ParseException("漫画屋：该章节为付费/VIP 章节，不支持绕过", url)
        }
        val imageUrls = doc.select("img.lazy-read").map { img ->
            extractImageUrlFromElement(img, url)
                ?: throw ParseException("漫画屋：章节图片地址缺失", url)
        }
        if (imageUrls.isEmpty()) {
            throw ParseException("漫画屋：未找到正文图片", url)
        }
        val headers = mapOf(
            "Referer" to url,
            "User-Agent" to config[userAgentKey],
        )
        return imageUrls.mapIndexed { index, imageUrl ->
            ContentPage(
                id = generateUid("${chapter.url}#$index"),
                url = imageUrl,
                preview = imageUrl,
                headers = headers,
                source = source,
            )
        }
    }

    private fun baseUrl(): String = "https://$domain"

    private suspend fun fetchDocument(url: String): Document =
        webClient.httpGet(url, getRequestHeaders()).parseHtml()

    private fun searchKeyword(filter: ContentListFilter): String? {
        return filter.query?.trim()?.takeIf { it.isNotEmpty() }
            ?: filter.author?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun validateFilterTags(filter: ContentListFilter) {
        if (filter.tags.isEmpty()) {
            return
        }
        val unknownKeys = filter.tags
            .map { it.key }
            .filter { key -> ALL_FILTER_ENTRIES.none { it.key == key } }
            .sorted()
        if (unknownKeys.isNotEmpty()) {
            throw ParseException(
                "漫画屋：不支持的筛选标签 key：${unknownKeys.joinToString()}",
                baseUrl(),
            )
        }
    }

    private fun resolveFilterEntry(filter: ContentListFilter): FilterEntry? {
        if (filter.tags.isEmpty()) {
            return null
        }
        validateFilterTags(filter)
        val selectedKeys = filter.tags.mapTo(HashSet()) { it.key }
        return ALL_FILTER_ENTRIES.firstOrNull { it.key in selectedKeys }
    }

    private fun sortPath(order: SortOrder): String = when (order) {
        SortOrder.UPDATED -> "/index.php/custom/update"
        SortOrder.POPULARITY -> "/index.php/custom/hot"
        SortOrder.POPULARITY_MONTH -> "/index.php/custom/month"
        SortOrder.POPULARITY_WEEK -> "/index.php/custom/week"
        SortOrder.POPULARITY_TODAY -> "/index.php/custom/day"
        SortOrder.RATING -> "/index.php/custom/score"
        else -> "/index.php/custom/update"
    }

    private fun parseHomeSection(doc: Document, section: HomeSection, url: String): List<Content> {
        val root = findHomeSection(doc, section)
            ?: throw ParseException("漫画屋：首页缺少栏目「${section.title}」", url)
        val cards = root.select(HOME_CARD_SELECTOR)
        val items = cards.mapNotNull(::parseCard).distinctBy { it.id }
        if (items.isEmpty()) {
            throw ParseException("漫画屋：首页栏目「${section.title}」没有可解析的作品", url)
        }
        return items
    }

    private fun findHomeSection(doc: Document, section: HomeSection): Element? = when (section) {
        HomeSection.FEATURED -> doc.selectFirst("div.in-sec-wr.in-fine")
        HomeSection.RISING -> doc.select("div.in-sec-wr").firstOrNull { sectionElement ->
            sectionElement.selectFirst("div.in-sec__head a[href*='/custom/ascension']") != null
        }

        HomeSection.COMPLETED -> doc.select("div.in-sec-wr").firstOrNull { sectionElement ->
            sectionElement.selectFirst("div.in-sec__head a[href*='/category/finish/2']") != null
        }

        HomeSection.RECENT -> doc.selectFirst("div.in-sec-update")
    }

    private fun parseCard(card: Element): Content? {
        val titleLink = card.selectFirst("p.comic__title > a[href]")
            ?: card.selectFirst("p.comic__title a[href]")
            ?: return null
        val title = titleLink.text().trim().takeIf { it.isNotEmpty() } ?: return null
        val comicPath = normalizeComicPath(titleLink.attrOrNull("href")) ?: return null
        return Content(
            id = generateUid(comicPath),
            title = title,
            altTitles = emptySet(),
            url = comicPath,
            publicUrl = comicPath.toAbsoluteUrl(domain),
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.SAFE,
            coverUrl = extractImageUrl(card, baseUrl()),
            tags = emptySet(),
            state = null,
            authors = parseCardAuthors(card),
            description = parseCardDescription(card),
            source = source,
        )
    }

    private fun parseCardAuthors(card: Element): Set<String> {
        val authorLine = card.selectFirst("p.comic-author")
            ?.text()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: card.select(".in-fine__info p.text")
                .map { it.text().trim() }
                .firstOrNull { it.startsWith("作者") }
            ?: return emptySet()
        val name = authorLine.replace(AUTHOR_PREFIX_REGEX, "").trim()
        return if (name.isEmpty()) emptySet() else setOf(name)
    }

    private fun parseCardDescription(card: Element): String? {
        val description = card.selectFirst("p.comic-feature, p.comic__feature")
            ?.text()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: card.select(".in-fine__info p.text")
                .map { it.text().trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("作者") && !it.startsWith("人气") }
        return description?.takeUnless { CARD_DATE_REGEX.matches(it) }
    }

    private fun parseDetailAuthors(doc: Document): Set<String> {
        val element = doc.selectFirst("div.de-info__box .comic-author .name a")
            ?: doc.selectFirst("div.de-info__box .comic-author .name")
            ?: doc.selectFirst("div.comic-author .name a")
            ?: return emptySet()
        val name = element.text().trim()
        return if (name.isEmpty()) emptySet() else setOf(name)
    }

    private fun parseDetailDescription(doc: Document): String? {
        return doc.selectFirst("div.comic-intro p.intro-total")
            ?.text()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("div.comic-intro p.intro")
                ?.text()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
    }

    private fun parseDetailState(doc: Document): ContentState? {
        val status = doc.select("div.de-chapter .de-chapter__title span")
            .map { it.text().trim() }
            .firstOrNull { it.contains("连载") || it.contains("完结") }
            ?: return null
        return when {
            status.contains("完结") -> ContentState.FINISHED
            status.contains("连载") -> ContentState.ONGOING
            else -> null
        }
    }

    private fun parseChapters(doc: Document, url: String): List<ContentChapter> {
        val container = doc.selectFirst("ul.chapter__list-box")
            ?: throw ParseException("漫画屋：详情页缺少章节列表", url)
        return container.select("li.j-chapter-item").map { item ->
            val link = item.selectFirst("a.j-chapter-link[href]")
                ?: item.selectFirst("a[href*='/chapter/']")
                ?: throw ParseException("漫画屋：章节条目缺少链接", url)
            val chapterPath = normalizeChapterPath(link.attrOrNull("href"))
                ?: throw ParseException("漫画屋：章节链接无法识别", url)
            val chapterTitle = link.text().trim().takeIf { it.isNotEmpty() }
            ContentChapter(
                id = generateUid(chapterPath),
                title = chapterTitle,
                number = parseChapterNumber(chapterTitle),
                volume = 0,
                url = chapterPath,
                scanlator = null,
                uploadDate = 0L,
                branch = null,
                source = source,
            )
        }
    }

    private fun parseChapterNumber(title: String?): Float {
        val text = title?.trim().orEmpty()
        for (regex in CHAPTER_NUMBER_REGEXES) {
            val number = regex.find(text)?.groupValues?.get(1)?.toFloatOrNull()
            if (number != null) {
                return number
            }
        }
        return 0f
    }

    private fun isListEmptyState(doc: Document): Boolean {
        if (doc.selectFirst("div.top-list, div.top-list__wr, div.top-list__box, div.update-list") != null) {
            return true
        }
        return doc.text().contains("今天更新了 0 本漫画")
    }

    private fun isEmptySearchHead(headText: String): Boolean {
        return headText.contains("暂时没有找到") ||
            headText.contains("为您推荐") ||
            (headText.contains("很遗憾") && headText.contains("推荐"))
    }

    private fun parsePagerLastPage(doc: Document): Int {
        val endHref = doc.selectFirst("#Pagination a.end[href]")?.attrOrNull("href") ?: return 1
        val lastSegment = endHref
            .substringBefore('#')
            .substringBefore('?')
            .trimEnd('/')
            .substringAfterLast('/')
        return lastSegment.toIntOrNull() ?: 1
    }

    private fun normalizeComicPath(href: String?): String? {
        val match = COMIC_PATH_REGEX.find(href?.trim().orEmpty()) ?: return null
        return "/index.php/comic/${match.groupValues[1]}"
    }

    private fun normalizeChapterPath(href: String?): String? {
        val match = CHAPTER_PATH_REGEX.find(href?.trim().orEmpty()) ?: return null
        return "/index.php/chapter/${match.groupValues[1]}"
    }

    private fun extractImageUrl(element: Element, baseUrl: String): String? {
        for (img in element.select("img")) {
            val resolved = extractImageUrlFromElement(img, baseUrl)
            if (resolved != null) {
                return resolved
            }
        }
        return null
    }

    private fun extractImageUrlFromElement(img: Element, baseUrl: String): String? {
        for (attr in IMAGE_ATTRS) {
            val raw = img.attrOrNull(attr) ?: continue
            if (isPlaceholderImage(raw)) {
                continue
            }
            val resolved = resolveUrl(raw, baseUrl)
            if (resolved != null) {
                return resolved
            }
        }
        return null
    }

    private fun resolveUrl(raw: String, baseUrl: String): String? {
        val value = raw.trim().takeIf { it.isNotEmpty() } ?: return null
        return when {
            value.startsWith("//") -> "https:$value"
            value.startsWith("http://") || value.startsWith("https://") -> value
            else -> baseUrl.toHttpUrlOrNull()?.resolve(value)?.toString() ?: value.toAbsoluteUrl(domain)
        }
    }

    private fun isPlaceholderImage(url: String): Boolean {
        val lower = url.trim().lowercase()
        if (lower.isEmpty() || lower.startsWith("data:")) {
            return true
        }
        return PLACEHOLDER_IMAGE_MARKERS.any { lower.contains(it) }
    }

    private data class FilterEntry(
        val group: String,
        val key: String,
        val title: String,
        val path: String,
        val section: HomeSection? = null,
    )

    private enum class HomeSection(val title: String) {
        FEATURED("精选"),
        RISING("上升最快"),
        COMPLETED("完结大作"),
        RECENT("最近更新"),
    }

    private companion object {
        const val SEARCH_PAGE_SIZE = 30
        const val HOME_CARD_SELECTOR =
            "div.in-fine__big, div.in-comic--type-a, div.in-comic--type-b, " +
                "div.common-comic-item, div.top-list__box-item"

        val HOME_ENTRIES = listOf(
            FilterEntry("首页栏目", "home:featured", "首页精选", "/", HomeSection.FEATURED),
            FilterEntry("首页栏目", "home:rising", "上升最快", "/", HomeSection.RISING),
            FilterEntry("首页栏目", "home:completed", "完结大作", "/", HomeSection.COMPLETED),
            FilterEntry("首页栏目", "home:recent", "最近更新", "/", HomeSection.RECENT),
        )

        val RANK_ENTRIES = listOf(
            FilterEntry("榜单", "rank:hot", "年度榜", "/index.php/custom/hot"),
            FilterEntry("榜单", "rank:month", "本月榜", "/index.php/custom/month"),
            FilterEntry("榜单", "rank:week", "本周榜", "/index.php/custom/week"),
            FilterEntry("榜单", "rank:day", "今日榜", "/index.php/custom/day"),
            FilterEntry("榜单", "rank:ascension", "上升榜", "/index.php/custom/ascension"),
            FilterEntry("榜单", "rank:score", "评分榜", "/index.php/custom/score"),
            FilterEntry("榜单", "rank:fav", "收藏榜", "/index.php/custom/fav"),
            FilterEntry("榜单", "rank:reward", "打赏榜", "/index.php/custom/reward"),
            FilterEntry("榜单", "rank:ticket", "月票榜", "/index.php/custom/ticket"),
        )

        val ALL_FILTER_ENTRIES = HOME_ENTRIES + RANK_ENTRIES

        val COMIC_PATH_REGEX = Regex("""(?:^|/)comic/([A-Za-z0-9_-]+)""")
        val CHAPTER_PATH_REGEX = Regex("""(?:^|/)chapter/([A-Za-z0-9_-]+)""")
        val AUTHOR_PREFIX_REGEX = Regex("""^作者\s*[:：]\s*""")
        val CARD_DATE_REGEX = Regex("""^\d{1,2}-\d{1,2}(?:\s+\d{1,2}:\d{2})?$""")
        val SEARCH_TOTAL_REGEX = Regex("""搜索结果\s*[（(]\s*(\d+)\s*[）)]""")
        val READ_PIC_REGEX = Regex(
            """readPic\s*\(\s*\d+\s*,\s*\d+\s*,\s*(\d+)\s*,\s*(\d+)\s*\)""",
        )
        val CHAPTER_NUMBER_REGEXES = listOf(
            Regex("""第\s*(\d+(?:\.\d+)?)"""),
            Regex("""^\s*(\d+(?:\.\d+)?)"""),
        )
        val IMAGE_ATTRS = listOf("data-original", "data-src", "src")
        val PLACEHOLDER_IMAGE_MARKERS = listOf(
            "lazyload_img",
            "bg_loadimg",
            "packs/mccms/empty.png",
            "imagecover_s.png",
        )
    }
}
