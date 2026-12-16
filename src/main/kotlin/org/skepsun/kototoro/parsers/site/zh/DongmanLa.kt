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
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentTagGroup
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.attrAsRelativeUrlOrNull
import org.skepsun.kototoro.parsers.util.attrOrNull
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.mapChapters
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.src
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.text.Normalizer
import java.util.EnumSet
import java.util.Locale

/**
 * 动漫啦（www.dongman.la）—— 服务端渲染的中文漫画站。
 *
 * 站点协议（2026-12 实测）：
 * - 列表：默认 `GET /manhua/serial/`，第 2 页起为 `/manhua/serial/{page}.html`；地区、状态、题材分别使用
 *   `/manhua/{region}/`、`/manhua/serial/`、`/manhua/finish/`、`/manhua/node/{1..10}/`，路径之间不能组合，
 *   查询参数也不能组合筛选。分页器显示首尾页码，取其中的最大页码作为总页数；超出总页数时站点仍返回 200
 *   和空态，因此解析前先按总页数拦截，避免异常响应被当作有效页。
 * - 排序：页面没有排序控件，`?sort=`、`?order=` 均被忽略，只有默认的最近更新顺序。
 * - 搜索：`GET /manhua/so/{keyword}/`（第 2 页起为 `{keyword}/{page}.html`）。关键词查不到时，中文关键词会
 *   返回一批与关键词无关的随机/模糊推荐卡，且没有单独的推荐区块标记；必须按标题或作者做相关性校验，
 *   整条推荐结果都要丢弃。匹配前先去掉查询词末尾的「漫画」后缀并做全半角/标点归一化。
 *   纯 ASCII 垃圾词则返回空态。
 * - 详情：`GET /manhua/detail/{id}/`，标题/封面/状态/作者/题材/简介在 `article.detail-panel`，章节在
 *   `#chapterList` 且新话在前，需要翻序并解析话号。
 * - 阅读：章节各页图只在 `GET /manhua/chapter/{id}/{chapterId}/all.html` 的
 *   `main[data-reading]` 正文容器 `div.flex.flex-col.items-center` 内的 `img.reader-img[data-src]` 中；
 *   同页还有详情封面和推荐区块的封面图，需按封面 URL / 推荐区块排除，不能宽泛排除整个 `/uploads/`。
 * - 站点没有账号登录体系，「阅读历史」保存在浏览器本地，因此不提供登录。
 */
@ContentSourceParser("DONGMANLA", "动漫啦", "zh", type = ContentType.MANGA)
internal class DongmanLa(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.DONGMANLA, pageSize = LIST_PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("www.dongman.la")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(SortOrder.UPDATED)

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isMultipleTagsSupported = false,
            isTagsExclusionSupported = false,
            isSearchSupported = true,
            isSearchWithFiltersSupported = false,
            isYearSupported = false,
            isYearRangeSupported = false,
            isOriginalLocaleSupported = false,
            isAuthorSearchSupported = false,
        )

    override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .add("Accept-Language", "zh-CN,zh;q=0.9")
        .build()

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val regions = REGIONS.map { (slug, title) ->
            ContentTag(title, "region:$slug", source)
        }.toSet()
        val genres = GENRES.map { (id, title) ->
            ContentTag(title, "node:$id", source)
        }.toSet()
        return ContentListFilterOptions(
            availableTags = regions + genres,
            tagGroups = listOf(
                ContentTagGroup("地区", regions),
                ContentTagGroup("题材", genres),
            ),
            availableStates = EnumSet.of(ContentState.ONGOING, ContentState.FINISHED),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        val url = buildListUrl(page, order, filter)
        val doc = fetchDocument(url)
        val totalPages = parseTotalPages(doc)
        if (page > 1 && (totalPages == null || page > totalPages)) {
            return emptyList()
        }
        val items = parseList(doc, url)
        val query = filter.query?.trim().orEmpty()
        return if (query.isEmpty()) items else filterSearchResults(items, query)
    }

    override suspend fun getDetails(manga: Content): Content {
        val url = manga.url.toAbsoluteUrl(domain)
        val doc = fetchDocument(url)
        return parseDetails(doc, manga, url)
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val url = buildChapterAllPagesUrl(chapter.url)
        val doc = fetchDocument(url)
        val images = parseReadingImages(doc, url)
        val headers = mapOf(
            "Referer" to "https://$domain/",
            "User-Agent" to config[userAgentKey],
        )
        return images.mapIndexed { index, imageUrl ->
            ContentPage(
                id = generateUid("${chapter.id}#$index"),
                url = imageUrl,
                preview = null,
                headers = headers,
                source = source,
            )
        }
    }

    internal fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) {
            return searchUrl(query, page)
        }
        val tagPath = filterTagPath(filter.tags)
        val state = filter.states.singleOrNull()
        val path = tagPath ?: when (state) {
            ContentState.FINISHED -> "/manhua/finish/"
            ContentState.ONGOING -> "/manhua/serial/"
            else -> "/manhua/serial/"
        }
        return pageUrl(path, page)
    }

    internal fun searchUrl(query: String, page: Int): String {
        val encoded = query.trim().urlEncoded().replace("+", "%20")
        return pageUrl("/manhua/so/$encoded/", page)
    }

    internal fun parseTotalPages(doc: Document): Int? {
        val pager = doc.selectFirst("div.mt-5.flex.justify-center") ?: return null
        var maxPage: Int? = null
        for (element in pager.select("a, span")) {
            val pageNumber = element.text().trim().toIntOrNull() ?: continue
            if (pageNumber > 0) {
                maxPage = maxOf(maxPage ?: 0, pageNumber)
            }
        }
        return maxPage
    }

    internal fun parseList(doc: Document, url: String = doc.location().ifEmpty { "https://$domain/" }): List<Content> {
        val classIdsByTitle = parseClassIdsByTitle(doc)
        val items = doc.select("li").mapNotNull { li ->
            val link = li.selectFirst("h2 a[href*='/manhua/detail/']") ?: return@mapNotNull null
            val itemUrl = link.attrAsRelativeUrlOrNull("href") ?: return@mapNotNull null
            val title = link.text().trim().ifEmpty {
                link.attrOrNull("title")?.removeSuffix("漫画")?.trim().orEmpty()
            }
            if (title.isEmpty()) {
                return@mapNotNull null
            }
            val description = li.selectFirst("p")?.text()?.trim()
            Content(
                id = generateUid(itemUrl),
                title = title,
                altTitles = emptySet(),
                url = itemUrl,
                publicUrl = itemUrl.toAbsoluteUrl(domain),
                rating = RATING_UNKNOWN,
                contentRating = null,
                coverUrl = li.selectFirst("img")?.src(),
                tags = parseListTags(li, classIdsByTitle),
                state = parseListState(li),
                authors = parseListAuthors(li),
                description = description,
                source = source,
            )
        }
        if (items.isNotEmpty()) {
            return items
        }
        if (isListEmptyState(doc)) {
            return emptyList()
        }
        throw ParseException("动漫啦：列表页面结构无法识别", url)
    }

    internal fun filterSearchResults(items: List<Content>, query: String): List<Content> {
        val normalizedQuery = normalizeSearchText(query).let { text ->
            text.removeSuffix("漫画").ifEmpty { text }
        }
        if (normalizedQuery.isEmpty()) {
            return emptyList()
        }
        return items.filter { item ->
            normalizeSearchText(item.title).contains(normalizedQuery) ||
                item.authors.any { normalizeSearchText(it).contains(normalizedQuery) }
        }
    }

    internal fun parseDetails(doc: Document, manga: Content, url: String): Content {
        val panel = doc.selectFirst("article.detail-panel")
            ?: throw ParseException("动漫啦：未找到作品详情", url)
        val title = panel.selectFirst("h1[itemprop=name]")?.text()?.trim().orEmpty()
        if (title.isEmpty()) {
            throw ParseException("动漫啦：详情页缺少作品标题", url)
        }
        val coverUrl = panel.selectFirst(".detail-cover img")?.src()
            ?: throw ParseException("动漫啦：详情页缺少封面", url)
        val description = panel.selectFirst(".detail-description [itemprop=description]")?.text()?.trim()
            ?: panel.selectFirst(".detail-description p")?.text()?.trim()
        val chapters = parseDetailChapters(doc, url)
        return manga.copy(
            title = title,
            coverUrl = coverUrl,
            largeCoverUrl = coverUrl,
            tags = parseDetailTags(panel),
            state = parseState(panel.selectFirst(".status-pill")?.text()),
            authors = parseDetailAuthors(panel),
            description = description,
            chapters = chapters,
        )
    }

    internal fun parseReadingImages(doc: Document, url: String): List<String> {
        val reader = doc.selectFirst("main[data-reading]")
            ?: throw ParseException("动漫啦：未找到阅读页正文容器", url)
        val coverUrl = resolveAbsoluteUrl(reader.attrOrNull("data-cover"), url)
        val gallery = reader.selectFirst("div.flex.flex-col.items-center")
            ?: throw ParseException("动漫啦：未找到阅读正文图片容器", url)
        val images = gallery.select("img.reader-img").mapNotNull { img ->
            if (img.hasAttr("data-cover") || isInsideRecommendation(img)) {
                return@mapNotNull null
            }
            val src = img.src()
                ?: resolveAbsoluteUrl(img.attrOrNull("data-src", "src"), url)
                ?: return@mapNotNull null
            if (sameImageUrl(src, coverUrl)) {
                return@mapNotNull null
            }
            src
        }.distinct()
        if (images.isEmpty()) {
            throw ParseException("动漫啦：该话没有可阅读图片", url)
        }
        return images
    }

    internal fun buildChapterAllPagesUrl(chapterUrl: String): String {
        val absolute = chapterUrl.toAbsoluteUrl(domain)
        return when {
            absolute.endsWith("/all.html") -> absolute
            CHAPTER_PAGE_FILE_REGEX.containsMatchIn(absolute) ->
                absolute.replace(CHAPTER_PAGE_FILE_REGEX, "/all.html")
            absolute.endsWith("/") -> "${absolute}all.html"
            else -> "$absolute/all.html"
        }
    }

    internal fun parseState(raw: String?): ContentState? {
        val text = raw?.trim().orEmpty()
        return when {
            text.contains("完结") || text.contains("完結") -> ContentState.FINISHED
            text.contains("连载") || text.contains("連載") -> ContentState.ONGOING
            else -> null
        }
    }

    internal fun parseChapterNumber(title: String, fallback: Int): Float {
        val match = CHAPTER_NUMBER_REGEX.find(title) ?: return fallback.toFloat()
        return match.groupValues[1].toFloatOrNull() ?: fallback.toFloat()
    }

    private fun parseDetailChapters(doc: Document, detailUrl: String): List<ContentChapter> {
        val container = doc.selectFirst("#chapterList")
            ?: throw ParseException("动漫啦：详情页缺少章节列表", detailUrl)
        val links = container.select("a[href*='/manhua/chapter/']")
        if (links.isEmpty()) {
            throw ParseException("动漫啦：详情页章节列表为空", detailUrl)
        }
        val chapters = links.mapChapters(reversed = true) { index, link ->
            val href = link.attrAsRelativeUrlOrNull("href") ?: return@mapChapters null
            val title = link.text().trim()
            if (title.isEmpty()) {
                return@mapChapters null
            }
            ContentChapter(
                id = generateUid(href),
                title = title,
                number = parseChapterNumber(title, index + 1),
                volume = 0,
                url = href,
                scanlator = null,
                uploadDate = 0L,
                branch = null,
                source = source,
            )
        }
        if (chapters.isEmpty()) {
            throw ParseException("动漫啦：未解析出有效章节", detailUrl)
        }
        return chapters
    }

    private fun parseListState(li: Element): ContentState? {
        val statusSpan = li.select("span")
            .firstOrNull { it.text().trim().startsWith("状态") }
            ?: return null
        val raw = statusSpan.text().trim().removePrefix("状态").trimStart(':', '：', ' ').trim()
        return parseState(raw)
    }

    private fun parseListAuthors(li: Element): Set<String> {
        val meta = li.select("span")
            .firstOrNull { it.text().trim().startsWith("作者") }
            ?: return emptySet()
        val raw = meta.text().trim().removePrefix("作者").trimStart(':', '：', ' ').trim()
        return splitNames(raw)
    }

    private fun parseListTags(li: Element, classIdsByTitle: Map<String, String>): Set<ContentTag> {
        val tagElement = li.select("div")
            .firstOrNull { it.text().trim().startsWith("标签") }
            ?: return emptySet()
        val raw = tagElement.text().trim().removePrefix("标签").trimStart(':', '：', ' ').trim()
        if (raw.isEmpty()) {
            return emptySet()
        }
        val tags = LinkedHashSet<ContentTag>()
        raw.split(TAG_SEPARATOR_REGEX).forEach { tag ->
            val title = tag.trim()
            if (title.isNotEmpty()) {
                tags += ContentTag(title, resolveListTagKey(title, classIdsByTitle), source)
            }
        }
        return tags
    }

    private fun resolveListTagKey(title: String, classIdsByTitle: Map<String, String>): String {
        REGIONS.entries.firstOrNull { it.value == title }?.let { return "region:${it.key}" }
        GENRES.entries.firstOrNull { it.value == title }?.let { return "node:${it.key}" }
        classIdsByTitle[title]?.let { return "class:$it" }
        return "class:$title"
    }

    private fun parseClassIdsByTitle(doc: Document): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for (link in doc.select("a[href*='/manhua/class/']")) {
            val href = link.attrOrNull("href") ?: continue
            val id = pathIdFromHref(href, CLASS_PATH_PREFIX) ?: continue
            val title = link.text().trim()
            if (title.isNotEmpty()) {
                result.putIfAbsent(title, id)
            }
        }
        return result
    }

    private fun parseDetailAuthors(panel: Element): Set<String> {
        val meta = panel.select("p.detail-meta")
            .firstOrNull { it.text().trim().startsWith("作者") }
            ?: return emptySet()
        val authors = LinkedHashSet<String>()
        val links = meta.select("a")
        if (links.isNotEmpty()) {
            links.map { it.text().trim() }.filterTo(authors) { it.isNotEmpty() }
        } else {
            val raw = meta.text().trim().removePrefix("作者").trimStart(':', '：', ' ').trim()
            authors += splitNames(raw)
        }
        return authors
    }

    private fun parseDetailTags(panel: Element): Set<ContentTag> {
        val tags = LinkedHashMap<String, ContentTag>()
        for (link in panel.select("a[href*='/manhua/class/'], a[href*='/manhua/node/']")) {
            val href = link.attrAsRelativeUrlOrNull("href") ?: continue
            val title = link.text().trim()
            if (title.isEmpty()) {
                continue
            }
            val key = pathIdFromHref(href, CLASS_PATH_PREFIX)?.let { "class:$it" }
                ?: pathIdFromHref(href, NODE_PATH_PREFIX)?.let { "node:$it" }
                ?: continue
            tags.putIfAbsent(key, ContentTag(title, key, source))
        }
        return tags.values.toSet()
    }

    private fun filterTagPath(tags: Set<ContentTag>): String? {
        for (tag in tags) {
            if (tag.key.startsWith("region:")) {
                val slug = tag.key.removePrefix("region:")
                if (slug in REGIONS) {
                    return "/manhua/$slug/"
                }
            }
        }
        for (tag in tags) {
            if (tag.key.startsWith("node:")) {
                val id = tag.key.removePrefix("node:")
                if (id in GENRES) {
                    return "/manhua/node/$id/"
                }
            }
        }
        for (tag in tags) {
            if (tag.key.startsWith(CLASS_KEY_PREFIX)) {
                val id = tag.key.removePrefix(CLASS_KEY_PREFIX).trim()
                if (CLASS_ID_REGEX.matches(id)) {
                    return "/manhua/class/$id/"
                }
            }
        }
        return null
    }

    private fun pathIdFromHref(href: String, prefix: String): String? {
        val path = href.substringBefore('?').substringBefore('#')
        if (!path.startsWith(prefix)) {
            return null
        }
        val id = path.removePrefix(prefix).substringBefore('/')
        return id.takeIf { CLASS_ID_REGEX.matches(it) }
    }

    private fun isListEmptyState(doc: Document): Boolean {
        val text = doc.selectFirst("main")?.text() ?: return false
        return text.contains("暂无相关漫画") ||
            text.contains("暂无漫画") ||
            (text.contains("没有找到") && text.contains("相关的漫画")) ||
            (text.contains("没有找到") && text.contains("的搜索结果"))
    }

    private fun isInsideRecommendation(element: Element): Boolean =
        element.parents().any { it.`is`(RECOMMENDATION_BLOCK_SELECTOR) }

    private fun sameImageUrl(first: String?, second: String?): Boolean {
        if (first.isNullOrEmpty() || second.isNullOrEmpty()) {
            return false
        }
        val firstKey = first.substringBefore('#').substringBefore('?')
        val secondKey = second.substringBefore('#').substringBefore('?')
        return firstKey == secondKey
    }

    private fun resolveAbsoluteUrl(raw: String?, baseUrl: String): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.startsWith("data:")) {
            return null
        }
        if (value.startsWith("//")) {
            return "https:$value"
        }
        val base = baseUrl.toHttpUrlOrNull() ?: return value.toAbsoluteUrl(domain)
        return base.resolve(value)?.toString() ?: value.toAbsoluteUrl(domain)
    }

    private fun pageUrl(path: String, page: Int): String {
        val normalizedPath = if (path.startsWith('/')) path else "/$path"
        val suffix = if (page <= 1) "" else "${page}.html"
        return "https://$domain$normalizedPath$suffix"
    }

    private fun splitNames(raw: String): Set<String> {
        if (raw.isEmpty()) {
            return emptySet()
        }
        val names = LinkedHashSet<String>()
        raw.split(NAME_SEPARATOR_REGEX).map { it.trim() }.filterTo(names) { it.isNotEmpty() }
        return names
    }

    private fun normalizeSearchText(raw: String): String =
        Normalizer.normalize(raw, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT)
            .filter { it.isLetterOrDigit() }

    private suspend fun fetchDocument(url: String): Document =
        webClient.httpGet(url, getRequestHeaders()).parseHtml()

    private companion object {
        const val LIST_PAGE_SIZE = 21

        val REGIONS: Map<String, String> = linkedMapOf(
            "japan" to "日本",
            "guochan" to "国产",
            "hongkongtaiwan" to "港台",
            "oumei" to "欧美",
            "hanguo" to "韩国",
            "other" to "其他",
        )

        val GENRES: Map<String, String> = linkedMapOf(
            "1" to "恐怖灵异",
            "2" to "少年热血",
            "3" to "少女爱情",
            "4" to "武侠格斗",
            "5" to "竞技体育",
            "6" to "侦探悬疑",
            "7" to "幽默搞笑",
            "8" to "科幻魔法",
            "9" to "其他漫画",
            "10" to "耽美百合",
        )

        val NAME_SEPARATOR_REGEX = Regex("[,，、/]+")
        val TAG_SEPARATOR_REGEX = Regex("[,，、/]+")
        val CHAPTER_NUMBER_REGEX = Regex("第\\s*(\\d+(?:\\.\\d+)?)\\s*(?:话|話|回|集)")
        val CHAPTER_PAGE_FILE_REGEX = Regex("/\\d+\\.html$")
        val CLASS_ID_REGEX = Regex("[A-Za-z0-9_-]+")
        const val CLASS_PATH_PREFIX = "/manhua/class/"
        const val NODE_PATH_PREFIX = "/manhua/node/"
        const val CLASS_KEY_PREFIX = "class:"
        const val RECOMMENDATION_BLOCK_SELECTOR =
            "section.similar-comics, .similar-comics, .comic-grid, .related-comics, " +
                ".recommend, [class*='recommend'], [id*='recommend']"
    }
}
