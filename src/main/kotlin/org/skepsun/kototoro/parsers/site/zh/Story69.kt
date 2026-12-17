package org.skepsun.kototoro.parsers.site.zh

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.HttpStatusException
import org.jsoup.nodes.Comment
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentListFilterCapabilities
import org.skepsun.kototoro.parsers.model.ContentListFilterOptions
import org.skepsun.kototoro.parsers.model.ContentPage
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentTagGroup
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.NovelChapterContent
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.addBrowserClientHints
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.urlDecode
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.nio.charset.StandardCharsets
import java.util.EnumSet

/**
 * 69story（69story.com）—— 匿名可访问的 WordPress story69 成人小说站，无账号体系。
 *
 * 站点协议（2026-12 实测）：
 * - 列表：首页 `/`、`/page/{n}`，分类 `/{slug}`、`/{slug}/page/{n}`，主题
 *   `/topic/{urlencoded}`、`/topic/{urlencoded}/page/{n}`，均 45 条/页。条目只在
 *   `main tr[id^=post-]` 中，顶部推广行是 `<tr class=post>`（没有 post id），必须跳过。
 * - 搜索：`/?s={query}` 始终返回 HTTP 200 的 error404 模板，没有搜索结果，因此不声明搜索。
 * - 筛选：站点只提供 5 个分类和热门主题，单个路径只能选一个分类或一个主题，分类与主题
 *   不能组合，也不支持排除；`getFilterOptions()` 暴露 5 个分类和首页侧栏的 45 个热门主题。
 * - 排序：页面没有排序控件，但 WordPress 主查询接受 `orderby=date|modified|title` 与
 *   `order=asc|desc`（分类、主题页同样生效），默认按发布日期倒序；不声明评论/评分排序。
 * - 详情：`/article/{id}-{slug}.html`（`?p={id}` 会 301 到该地址），单篇只有一个章节。
 *   标题在 `article h1.entry-title`，分类在 `header .cat-list-icon`，标签在
 *   `footer .tag-list-icon a[href*=/topic/]`；正文在 `article div.entry-content`。
 *   正文清洗脚本、广告、隐藏节点、水印与危险属性后以完整 HTML 的 data URL 返回。
 * - 分页越界：站点返回 HTTP 404；`page > 1` 转为空列表，首页 404 抛 [NotFoundException]。
 * - 登录：站点没有账号体系，匿名即可阅读全部内容，不实现登录。
 */
@ContentSourceParser("STORY69", "69story", "zh", type = ContentType.HENTAI_NOVEL)
internal class Story69(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.STORY69, pageSize = PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("69story.com", "www.69story.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add("User-Agent", config[userAgentKey])
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .add("Accept-Language", "zh-TW,zh;q=0.9")
        .addBrowserClientHints(config[userAgentKey])
        .build()

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.NEWEST,
        SortOrder.NEWEST_ASC,
        SortOrder.UPDATED,
        SortOrder.UPDATED_ASC,
        SortOrder.ALPHABETICAL,
        SortOrder.ALPHABETICAL_DESC,
    )

    override val defaultSortOrder: SortOrder = SortOrder.NEWEST

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isMultipleTagsSupported = false,
            isTagsExclusionSupported = false,
            isSearchSupported = false,
            isSearchWithFiltersSupported = false,
            isYearSupported = false,
            isYearRangeSupported = false,
            isOriginalLocaleSupported = false,
            isAuthorSearchSupported = false,
        )

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val categoryTags = CATEGORIES.mapTo(linkedSetOf()) { (slug, title) ->
            ContentTag(title = title, key = "$CATEGORY_PREFIX$slug", source = source)
        }
        val topicTags = TOPICS.mapTo(linkedSetOf()) { (slug, title) ->
            ContentTag(title = title, key = "$TOPIC_PREFIX$slug", source = source)
        }
        return ContentListFilterOptions(
            availableTags = linkedSetOf<ContentTag>().apply {
                addAll(categoryTags)
                addAll(topicTags)
            },
            tagGroups = listOf(
                ContentTagGroup(title = "分類", tags = categoryTags, isExclusive = true),
                ContentTagGroup(title = "主題", tags = topicTags, isExclusive = true),
            ),
        )
    }

    override suspend fun getListPage(
        page: Int,
        order: SortOrder,
        filter: ContentListFilter,
    ): List<Content> {
        if (page < 1) {
            return emptyList()
        }
        // 站点没有可用的服务端搜索，不能把首页列表当作搜索结果返回。
        if (!filter.query.isNullOrBlank()) {
            return emptyList()
        }
        val url = buildListUrl(page, order, filter)
        val doc = try {
            fetchDocument(url)
        } catch (e: NotFoundException) {
            if (page > 1) {
                return emptyList()
            }
            throw e
        }
        if (isNotFoundPage(doc)) {
            if (page > 1) {
                return emptyList()
            }
            throw NotFoundException("69story：列表页不存在", url)
        }
        val pagination = parsePagination(doc)
        if (pagination != null) {
            val maxPage = pagination.maxPage
            val activePage = pagination.activePage
            if (maxPage != null && page > maxPage) {
                return emptyList()
            }
            if (maxPage != null && activePage != null && activePage > maxPage) {
                return emptyList()
            }
        }
        val items = parseListPosts(doc)
        if (items.isEmpty()) {
            if (page > 1) {
                return emptyList()
            }
            if (pagination?.maxPage == 0) {
                return emptyList()
            }
            throw ParseException("69story：列表页缺少小说条目", url)
        }
        return items
    }

    override suspend fun getDetails(manga: Content): Content {
        val articlePath = resolveArticlePath(manga.url)
            ?: throw ParseException("69story：无法识别文章地址", manga.url)
        val articleId = articleIdFromPath(articlePath)
            ?: throw ParseException("69story：无法识别文章 ID", manga.url)
        val url = "https://$domain$articlePath"
        val doc = fetchDocument(url)
        if (isNotFoundPage(doc)) {
            throw NotFoundException("69story：文章不存在或已下架", url)
        }
        val article = findMainArticle(doc, articleId)
            ?: throw ParseException("69story：文章页缺少文章主体", url)
        val title = article.selectFirst("h1.entry-title")
            ?.text()
            ?.let(::normalizeText)
            ?.takeIf { it.isNotEmpty() }
            ?: manga.title
        if (title.isBlank()) {
            throw ParseException("69story：文章标题为空", url)
        }
        val canonicalPath = "/article/$articleId"
        val chapters = listOf(
            ContentChapter(
                id = generateUid(canonicalPath),
                title = title,
                number = 1f,
                volume = 0,
                url = articlePath,
                scanlator = null,
                uploadDate = 0L,
                branch = null,
                source = source,
            ),
        )
        return manga.copy(
            title = title,
            contentRating = ContentRating.ADULT,
            tags = parseDetailTags(article).ifEmpty { manga.tags },
            chapters = chapters,
            source = source,
        )
    }

    override suspend fun getChapterContent(chapter: ContentChapter): NovelChapterContent? {
        val articlePath = resolveArticlePath(chapter.url)
            ?: throw ParseException("69story：无法识别章节地址", chapter.url)
        val articleId = articleIdFromPath(articlePath)
        val url = "https://$domain$articlePath"
        val doc = fetchDocument(url)
        if (isNotFoundPage(doc)) {
            throw NotFoundException("69story：章节不存在或已下架", url)
        }
        doc.outputSettings().prettyPrint(false)
        val article = findMainArticle(doc, articleId)
            ?: throw ParseException("69story：章节页缺少文章主体", url)
        val container = article.selectFirst("div.entry-content")
            ?: throw ParseException("69story：章节页缺少正文内容", url)
        val images = sanitizeChapterContent(container)
        if (normalizeText(container.text()).isEmpty() && images.isEmpty()) {
            throw ParseException("69story：章节正文为空", url)
        }
        val html = buildChapterHtml(chapter.title, container.html())
        return NovelChapterContent(html = html, images = images)
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val content = getChapterContent(chapter)
            ?: throw ParseException("69story：章节正文为空", "https://$domain/${chapter.url.trimStart('/')}")
        return listOf(
            ContentPage(
                id = generateUid(chapter.url),
                url = content.html.toDataUrl(),
                preview = null,
                source = source,
            ),
        )
    }

    override suspend fun getPageUrl(page: ContentPage): String = page.url

    private suspend fun fetchDocument(url: String): Document {
        val response = try {
            webClient.httpGet(url, getRequestHeaders())
        } catch (e: NotFoundException) {
            throw e
        } catch (e: HttpStatusException) {
            throw ParseException("69story：HTTP ${e.statusCode}", url, e)
        }
        val code = response.code
        if (code == 404) {
            response.close()
            throw NotFoundException("69story：页面不存在", url)
        }
        if (code !in 200..299) {
            response.close()
            throw ParseException("69story：HTTP $code", url)
        }
        return response.parseHtml()
    }

    private fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val basePath = resolveFilterPath(filter.tags)
        val pagePath = when {
            page <= 1 -> basePath
            basePath == "/" -> "/page/$page"
            else -> "$basePath/page/$page"
        }
        return "https://$domain$pagePath${orderQuery(order)}"
    }

    private fun resolveFilterPath(tags: Set<ContentTag>): String {
        for (tag in tags) {
            val key = tag.key.trim()
            if (key.startsWith(CATEGORY_PREFIX)) {
                val slug = key.removePrefix(CATEGORY_PREFIX).trim().lowercase()
                if (CATEGORY_TITLES.containsKey(slug)) {
                    return "/$slug"
                }
            } else if (key.startsWith(TOPIC_PREFIX)) {
                val topic = key.removePrefix(TOPIC_PREFIX).trim()
                if (topic.isNotEmpty()) {
                    return "/topic/${topic.urlPathEncoded()}"
                }
            }
        }
        return "/"
    }

    private fun orderQuery(order: SortOrder): String = when (order) {
        SortOrder.NEWEST_ASC -> "?orderby=date&order=asc"
        SortOrder.UPDATED -> "?orderby=modified&order=desc"
        SortOrder.UPDATED_ASC -> "?orderby=modified&order=asc"
        SortOrder.ALPHABETICAL -> "?orderby=title&order=asc"
        SortOrder.ALPHABETICAL_DESC -> "?orderby=title&order=desc"
        // 站点默认即 orderby=date&order=desc，保持首页规范 URL 不带查询参数。
        else -> ""
    }

    private fun parseListPosts(doc: Document): List<Content> {
        val scope = doc.selectFirst("main") ?: doc
        return scope.select("tr[id^=post-]")
            .filterNot(::isExcludedArea)
            .mapNotNull(::parseListRow)
    }

    private fun parseListRow(row: Element): Content? {
        val rowId = row.id().removePrefix("post-")
        if (rowId.isEmpty() || rowId.any { !it.isDigit() }) {
            return null
        }
        val link = row.selectFirst("td.entry-content a[rel~=bookmark][href]")
            ?: row.selectFirst("td.entry-content a[href]")
            ?: return null
        val href = normalizeSitePath(link.attr("href")) ?: return null
        val articleId = articleIdFromPath(href) ?: return null
        val title = stripListTitle(link.text())
        if (title.isEmpty()) {
            return null
        }
        val categoryTag = parseListCategory(row)
        return Content(
            id = generateUid("/article/$articleId"),
            title = title,
            altTitles = emptySet(),
            url = href,
            publicUrl = href.toAbsoluteUrl(domain),
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = null,
            tags = categoryTag?.let { setOf(it) } ?: emptySet(),
            state = null,
            authors = emptySet(),
            source = source,
        )
    }

    private fun parseListCategory(row: Element): ContentTag? {
        val anchor = row.selectFirst("td.entry-header a[href]") ?: return null
        val path = normalizeSitePath(anchor.attr("href")) ?: return null
        val slug = CATEGORY_PATH_REGEX.matchEntire(path)
            ?.groupValues
            ?.get(1)
            ?.lowercase()
            ?: return null
        val title = CATEGORY_TITLES[slug] ?: return null
        return ContentTag(title = title, key = "$CATEGORY_PREFIX$slug", source = source)
    }

    private fun stripListTitle(raw: String): String {
        val normalized = normalizeText(raw)
        val slash = normalized.lastIndexOf('/')
        if (slash > 0) {
            val prefix = normalized.substring(0, slash).trim()
            val suffix = normalized.substring(slash + 1).trim()
            if (prefix.isNotEmpty() &&
                suffix.contains("成人") &&
                NOVEL_SUFFIX_ENDINGS.any { suffix.endsWith(it) }
            ) {
                return prefix
            }
        }
        return normalized
    }

    private fun findMainArticle(doc: Document, articleId: String?): Element? {
        if (articleId != null) {
            doc.selectFirst("article#post-$articleId")?.let { return it }
        }
        val title = doc.selectFirst("article h1.entry-title")
            ?: doc.selectFirst("h1.entry-title")
            ?: return null
        var node: Element? = title
        while (node != null) {
            if (node.tagName().equals("article", ignoreCase = true)) {
                return node
            }
            node = node.parent()
        }
        return doc.select("article").firstOrNull { it.selectFirst("h1.entry-title") != null }
    }

    private fun parseDetailTags(article: Element): Set<ContentTag> {
        val tags = linkedSetOf<ContentTag>()
        val header = article.selectFirst("header.entry-header") ?: article
        for (anchor in header.select("a[href]")) {
            val path = normalizeSitePath(anchor.attr("href")) ?: continue
            val slug = CATEGORY_PATH_REGEX.matchEntire(path)
                ?.groupValues
                ?.get(1)
                ?.lowercase()
                ?: continue
            val title = CATEGORY_TITLES[slug] ?: continue
            tags += ContentTag(title = title, key = "$CATEGORY_PREFIX$slug", source = source)
        }
        val footer = article.selectFirst("footer.entry-footer")
        if (footer != null) {
            val container = footer.selectFirst("ul.tag-list-icon") ?: footer
            for (anchor in container.select("a[href]")) {
                val path = normalizeSitePath(anchor.attr("href")) ?: continue
                val match = TOPIC_PATH_REGEX.matchEntire(path) ?: continue
                val slug = decodeSlug(match.groupValues[1]).trim()
                if (slug.isEmpty()) {
                    continue
                }
                val title = normalizeText(anchor.text()).ifEmpty { slug }
                tags += ContentTag(title = title, key = "$TOPIC_PREFIX$slug", source = source)
            }
        }
        return tags
    }

    private fun isExcludedArea(el: Element): Boolean =
        generateSequence(el) { it.parent() }.any { node ->
            node.tagName() == "footer" ||
                node.tagName() == "aside" ||
                node.hasClass("sidebar") ||
                node.id() == "sidebar" ||
                node.id() == "related-entries" ||
                node.classNames().any { name ->
                    name.contains("recommend", ignoreCase = true) ||
                        name.contains("related", ignoreCase = true)
                }
        }

    private fun isNotFoundPage(doc: Document): Boolean {
        if (doc.selectFirst("section.error-404, .error-404") != null) {
            return true
        }
        if (doc.body()?.hasClass("error404") == true) {
            return true
        }
        if (doc.selectFirst("article") != null) {
            return false
        }
        val heading = normalizeText(doc.selectFirst("h1")?.text().orEmpty()).lowercase()
        val title = normalizeText(doc.title()).lowercase()
        return heading.contains("page can") ||
            heading.contains("找不到") ||
            title.contains("很抱歉") ||
            title.contains("page not found")
    }

    private fun parsePagination(doc: Document): Pagination? {
        val nav = doc.selectFirst("main ul.pagination")
            ?: doc.selectFirst("ul.pagination")
            ?: return null
        val pageInfo = PAGE_INFO_REGEX.find(nav.selectFirst("span.pages")?.text().orEmpty())
        var activePage = pageInfo?.groupValues?.get(1)?.toIntOrNull()
        var maxPage = pageInfo?.groupValues?.get(2)?.toIntOrNull()
        if (maxPage == null) {
            for (anchor in nav.select("a[href]")) {
                val number = parsePageFromHref(anchor.attr("href"))
                    ?: anchor.text().trim().toIntOrNull()
                    ?: continue
                if (maxPage == null || number > maxPage) {
                    maxPage = number
                }
            }
        }
        if (activePage == null && maxPage == null) {
            return null
        }
        return Pagination(activePage = activePage, maxPage = maxPage)
    }

    private fun parsePageFromHref(href: String): Int? {
        val path = href.substringBefore('?').substringBefore('#')
        val pathMatch = PAGE_PATH_REGEX.find(path)
        if (pathMatch != null) {
            return pathMatch.groupValues[1].toIntOrNull()
        }
        val query = href.substringAfter('?', "").substringBefore('#')
        return query.split('&')
            .firstOrNull { it.startsWith("page=") }
            ?.removePrefix("page=")
            ?.toIntOrNull()
    }

    private fun resolveArticlePath(raw: String): String? {
        val path = normalizeSitePath(raw) ?: return null
        return path.takeIf { ARTICLE_PATH_REGEX.matches(it) }
    }

    private fun articleIdFromPath(path: String): String? =
        ARTICLE_PATH_REGEX.matchEntire(path)?.groupValues?.get(1)

    private fun normalizeSitePath(raw: String): String? {
        val resolved = resolveSiteHref(raw) ?: return null
        return resolved.substringBefore('?').substringBefore('#')
    }

    private fun resolveSiteHref(raw: String): String? {
        val href = raw.trim()
        if (href.isEmpty() || href.startsWith("#")) {
            return null
        }
        if (href.startsWith("/") && !href.startsWith("//")) {
            return href.substringBefore('#')
        }
        val absolute = if (href.startsWith("//")) "https:$href" else href
        val parsed = absolute.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "http" && parsed.scheme != "https") {
            return null
        }
        if (!isSiteHost(parsed.host)) {
            return null
        }
        val query = parsed.encodedQuery?.let { "?$it" }.orEmpty()
        return parsed.encodedPath + query
    }

    private fun isSiteHost(host: String): Boolean {
        val normalized = host.lowercase().removePrefix("www.")
        val current = domain.lowercase().removePrefix("www.")
        return normalized == current || normalized == "69story.com"
    }

    private fun decodeSlug(segment: String): String {
        val decoded = try {
            segment.urlDecode()
        } catch (_: IllegalArgumentException) {
            segment
        }
        return decoded.takeIf { it.isNotBlank() } ?: segment
    }

    private fun normalizeText(raw: String): String =
        raw.replace(REGEX_WHITESPACE, " ").trim()

    private fun sanitizeChapterContent(container: Element): List<NovelChapterContent.NovelImage> {
        container.select(DANGEROUS_SELECTOR).remove()
        removeComments(container)
        removeHiddenElements(container)
        removeAdContainers(container)
        removeWatermarkElements(container)
        sanitizeAttributes(container)
        val images = sanitizeImages(container)
        sanitizeAnchors(container)
        sanitizeTextNodes(container)
        removeEmptyBlocks(container)
        return images
    }

    private fun removeComments(node: Node) {
        for (child in node.childNodes().toList()) {
            when (child) {
                is Comment -> child.remove()
                is Element -> removeComments(child)
            }
        }
    }

    private fun removeHiddenElements(container: Element) {
        val hidden = container.select("*").filter { el ->
            if (el === container) {
                return@filter false
            }
            val style = el.attr("style").replace(REGEX_WHITESPACE, "").lowercase()
            el.hasAttr("hidden") ||
                el.attr("aria-hidden").equals("true", ignoreCase = true) ||
                style.contains("display:none") ||
                style.contains("visibility:hidden") ||
                el.classNames().any { name ->
                    name.equals("d-none", ignoreCase = true) ||
                        name.equals("hidden", ignoreCase = true) ||
                        name.equals("screen-reader-text", ignoreCase = true) ||
                        name.equals("sr-only", ignoreCase = true)
                }
        }
        hidden.forEach { it.remove() }
    }

    private fun removeAdContainers(container: Element) {
        val markers = container.select("*").filter { el ->
            if (el === container) {
                return@filter false
            }
            (el.classNames() + el.id()).any(::isAdMarker)
        }
        markers.forEach { it.remove() }
    }

    private fun isAdMarker(value: String): Boolean {
        val marker = value.lowercase()
        return marker == "ad" ||
            marker == "ads" ||
            marker == "adsbygoogle" ||
            marker.startsWith("ad-") ||
            marker.startsWith("ads-") ||
            marker.startsWith("advert") ||
            marker.contains("sponsor") ||
            marker.contains("watermark")
    }

    private fun removeWatermarkElements(container: Element) {
        val markers = container.select("*").filter { el ->
            if (el === container) {
                return@filter false
            }
            val text = normalizeText(el.text()).lowercase()
            text.isNotEmpty() && text in WATERMARK_TEXTS
        }
        markers.forEach { it.remove() }
    }

    private fun sanitizeAttributes(container: Element) {
        for (el in listOf(container) + container.select("*")) {
            val allowed = ALLOWED_ATTRIBUTES[el.tagName().lowercase()].orEmpty().toMutableSet()
            allowed.add("referrerpolicy")
            for (attribute in el.attributes().asList()) {
                val key = attribute.key.lowercase()
                if (key !in allowed) {
                    el.removeAttr(attribute.key)
                }
            }
            for (attribute in el.attributes().asList()) {
                val value = attribute.value
                val cleaned = value.sanitizeControlChars()
                if (cleaned != value) {
                    el.attr(attribute.key, cleaned)
                }
            }
        }
    }

    private fun sanitizeImages(container: Element): List<NovelChapterContent.NovelImage> {
        val images = mutableListOf<NovelChapterContent.NovelImage>()
        for (img in container.select("img").toList()) {
            val rawSrc = img.attr("src").trim()
            val cleanedSrc = rawSrc.filter { !it.isForbiddenControl() && it != ' ' }
            val resolvedSrc = resolveImageUrl(cleanedSrc)
            if (cleanedSrc.isEmpty() || resolvedSrc == null) {
                img.remove()
                continue
            }
            img.attr("src", resolvedSrc)
            img.attr("referrerpolicy", "no-referrer")
            images += NovelChapterContent.NovelImage(
                url = resolvedSrc,
                headers = mapOf("Referer" to "https://$domain/"),
            )
        }
        return images
    }

    private fun resolveImageUrl(src: String): String? {
        if (src.isEmpty()) {
            return null
        }
        val resolved = when {
            src.startsWith("//") -> "https:$src"
            src.startsWith("/") -> "https://$domain$src"
            src.startsWith("http://", ignoreCase = true) ||
                src.startsWith("https://", ignoreCase = true) -> src
            src.startsWith("#") || src.startsWith("?") -> return null
            REGEX_SCHEME.containsMatchIn(src) -> return null
            else -> "https://$domain/$src"
        }
        val parsed = resolved.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "http" && parsed.scheme != "https") {
            return null
        }
        return parsed.toString()
    }

    private fun sanitizeAnchors(container: Element) {
        for (anchor in container.select("a[href]")) {
            val cleaned = anchor.attr("href").filter { it.code > 0x20 }
            val isRelative = cleaned.isNotEmpty() &&
                !cleaned.startsWith("//") &&
                !REGEX_SCHEME.containsMatchIn(cleaned)
            val isHttp = cleaned.startsWith("http://", ignoreCase = true) ||
                cleaned.startsWith("https://", ignoreCase = true)
            if (!isRelative && !isHttp) {
                anchor.removeAttr("href")
            } else {
                anchor.attr("href", cleaned)
            }
        }
    }

    private fun sanitizeTextNodes(node: Node) {
        for (child in node.childNodes().toList()) {
            when (child) {
                is TextNode -> {
                    val original = child.wholeText
                    val cleaned = original.sanitizeControlChars()
                        .replace(WATERMARK_REGEX, "")
                    if (cleaned != original) {
                        child.text(cleaned)
                    }
                }
                is Element -> sanitizeTextNodes(child)
            }
        }
    }

    private fun removeEmptyBlocks(container: Element) {
        var changed = true
        while (changed) {
            changed = false
            for (el in container.select("div, p, span, section, article, header, footer").toList()) {
                if (el === container) {
                    continue
                }
                if (el.selectFirst("img, br, hr") == null && normalizeText(el.text()).isEmpty()) {
                    el.remove()
                    changed = true
                }
            }
        }
    }

    private fun buildChapterHtml(title: String?, contentHtml: String): String = buildString {
        append("<!DOCTYPE html><html><head><meta charset=\"utf-8\"/>")
        append("<style>")
        append(
            "body{font-family:\"Noto Serif SC\",\"PingFang SC\",sans-serif;padding:16px;margin:0;" +
                "line-height:1.9;font-size:1.05rem;}img{max-width:100%;height:auto;}" +
                "p{margin:0 0 1rem;}h1{font-size:1.3rem;margin-bottom:1rem;}",
        )
        append("</style></head><body>")
        val pageTitle = title?.sanitizeControlChars()?.replace(WATERMARK_REGEX, "")?.trim().orEmpty()
        if (pageTitle.isNotEmpty()) {
            append("<h1>").append(pageTitle.escapeHtml()).append("</h1>")
        }
        append(contentHtml.sanitizeControlChars())
        append("</body></html>")
    }

    private fun String.urlPathEncoded(): String = urlEncoded().replace("+", "%20")

    private fun String.toDataUrl(): String {
        val encoded = context.encodeBase64(toByteArray(StandardCharsets.UTF_8))
        return "data:text/html;charset=utf-8;base64,$encoded"
    }

    private fun String.sanitizeControlChars(): String {
        if (none { it.isForbiddenControl() }) {
            return this
        }
        return buildString(length) {
            for (ch in this@sanitizeControlChars) {
                when {
                    !ch.isForbiddenControl() -> append(ch)
                    ch == '\n' || ch == '\r' || ch == '\t' -> append(' ')
                }
            }
        }
    }

    private fun Char.isForbiddenControl(): Boolean = code < 0x20 || code in 0x7F..0x9F

    private fun String.escapeHtml(): String = buildString(length) {
        for (ch in this@escapeHtml) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                else -> append(ch)
            }
        }
    }

    private data class Pagination(
        val activePage: Int?,
        val maxPage: Int?,
    )

    private companion object {
        const val PAGE_SIZE = 45
        const val CATEGORY_PREFIX = "category:"
        const val TOPIC_PREFIX = "topic:"

        const val DANGEROUS_SELECTOR =
            "script,style,ins,iframe,object,embed,svg,meta,link,form,nav,noscript,template,canvas,video,audio," +
                "button,input,select,textarea"

        val CATEGORY_PATH_REGEX = Regex("""^/([a-z0-9-]+)/?$""")
        val TOPIC_PATH_REGEX = Regex("""^/topic/([^/]+)/?$""")
        val ARTICLE_PATH_REGEX = Regex("""^/article/(\d{1,12})(?:-[^/]+)?\.html$""")
        val PAGE_PATH_REGEX = Regex("""/page/(\d+)(?:/|$)""")
        val PAGE_INFO_REGEX = Regex("""分頁\s*(\d+)\s*/\s*(\d+)""")
        val REGEX_WHITESPACE = Regex("""\s+""")
        val REGEX_SCHEME = Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*:""")
        val WATERMARK_REGEX = Regex("""(?i)(?:https?://)?(?:www\.)?69story\.com/?|69\s*成人小說網""")

        val NOVEL_SUFFIX_ENDINGS = setOf("小說", "小说", "文學", "文学")
        val WATERMARK_TEXTS = setOf(
            "69story.com",
            "www.69story.com",
            "69 成人小說網",
            "69成人小說網",
        )

        val ALLOWED_ATTRIBUTES = mapOf(
            "a" to setOf("href", "title"),
            "img" to setOf("src", "alt", "title", "width", "height"),
            "td" to setOf("colspan", "rowspan"),
            "th" to setOf("colspan", "rowspan"),
        )

        // 2026-12 站点真实分类（slug, 显示名）。
        val CATEGORIES = listOf(
            "wife" to "人妻熟女",
            "school" to "學生校園",
            "family" to "家庭亂倫",
            "bdsm-abuse" to "強暴虐待",
            "sex-in-the-city" to "都市生活",
        )

        val CATEGORY_TITLES = CATEGORIES.toMap()

        // 2026-12 首页侧栏「熱門成人小說主題」真实条目（slug, 显示名）。
        val TOPICS = listOf(
            "性感" to "性感",
            "公司" to "公司",
            "學生" to "學生",
            "乳頭" to "乳頭",
            "陰唇" to "陰唇",
            "老婆" to "老婆",
            "高潮" to "高潮",
            "陰蒂" to "陰蒂",
            "愛撫" to "愛撫",
            "勃起" to "勃起",
            "陰道" to "陰道",
            "口交" to "口交",
            "同學" to "同學",
            "內褲" to "內褲",
            "弟弟" to "弟弟",
            "做愛" to "做愛",
            "陽具" to "陽具",
            "暴露" to "暴露",
            "呻吟" to "呻吟",
            "陰莖" to "陰莖",
            "大學" to "大學",
            "龜頭" to "龜頭",
            "學校" to "學校",
            "處女" to "處女",
            "射精" to "射精",
            "淫蕩" to "淫蕩",
            "精液" to "精液",
            "子宮" to "子宮",
            "乳房" to "乳房",
            "小穴" to "小穴",
            "第一次" to "第一次",
            "肉棒" to "肉棒",
            "浴室" to "浴室",
            "雞巴" to "雞巴",
            "快感" to "快感",
            "內衣" to "內衣",
            "胸罩" to "胸罩",
            "淫水" to "淫水",
            "少女" to "少女",
            "奶子" to "奶子",
            "老公" to "老公",
            "陰戶" to "陰戶",
            "美女" to "美女",
            "胸部" to "胸部",
            "屁股" to "屁股",
        )
    }
}
