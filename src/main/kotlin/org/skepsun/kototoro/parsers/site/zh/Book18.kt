package org.skepsun.kototoro.parsers.site.zh

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.HttpStatusException
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.core.PagedContentParser
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.*
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.*
import java.nio.charset.StandardCharsets
import java.util.EnumSet

/**
 * 色文网（book18.org）——繁体中文成人小说站，服务端渲染。
 *
 * 站点协议（2026-12 实测）：
 * - 长篇小说列表：`/?page={page}&per-page=50&sort={sort}`，`sort` 支持 modified（最新）、
 *   hits（最多）、views（最火）、score（推薦）、likes（最好）；`?q=` 为服务端搜索。
 * - 短篇文章列表：`/article/index`，分类 `/category/{id}`，关键词 `/k/{keyword}`；
 *   三者均支持 `?q=` 与分页，但站点不接受排序参数（`sort` 仅对长篇列表生效）。
 *   分类/关键词页可叠加 `category_id={id}`。
 * - 列表来自唯一的 `ul.list-group`；查不到时主列表为空，而侧栏「相關搜索」/底部推荐
 *   不能当作搜索结果，必须只解析主列表。越界页码站点仍返回 HTTP 200 的末页内容，
 *   需要对比分页当前页/最大页并返回空列表。
 * - 目录页 `/chapters/{slug}`：`h1.d-inline-block` + 主目录 `ul.list-group`，章节链接为
 *   纯数字路径 `/265853`，条目文本附带「作者：...」；底部推薦列表需排除。
 * - 单篇页 `/article/{id}`：`h1.title` + `#content`（可能没有 `reader` class），只有一个
 *   章节；长篇阅读页与单篇页正文均为 `#content`（长篇带 `reader`），每段末尾的
 *   `<span class="d-none">book18.org</span>` 是水印，需要清洗。
 * - 反爬：部分请求会跳到 `goto2.cc/block` 或返回含该标记的页面，解析前检测并抛
 *   [ParseException]（保留请求 URL 上下文）。
 * - 登录：站点有 Yii 账号表单，但匿名访问全部小说、章节、分类和搜索均不受限，
 *   收藏/历史存于浏览器 localStorage，登录不会稳定提升可访问内容，因此不实现登录。
 */
@ContentSourceParser("BOOK18", "色文网", "zh", type = ContentType.HENTAI_NOVEL)
internal class Book18(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.BOOK18, pageSize = PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("www.book18.org", "book18.org")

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
        SortOrder.UPDATED,
        SortOrder.POPULARITY,
        SortOrder.RATING,
    )

    override val defaultSortOrder: SortOrder = SortOrder.UPDATED

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isMultipleTagsSupported = false,
            isTagsExclusionSupported = false,
            isSearchSupported = true,
            isSearchWithFiltersSupported = true,
            isYearSupported = false,
            isYearRangeSupported = false,
            isOriginalLocaleSupported = false,
            isAuthorSearchSupported = false,
        )

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val categoryTags = CATEGORIES.mapTo(linkedSetOf()) { (id, title) ->
            ContentTag(title = title, key = "$CATEGORY_PREFIX$id", source = source)
        }
        val sectionTags = linkedSetOf(
            ContentTag(title = "長篇", key = SECTION_LONG_KEY, source = source),
            ContentTag(title = "短篇", key = SECTION_SHORT_KEY, source = source),
        )
        return ContentListFilterOptions(
            availableTags = linkedSetOf<ContentTag>().apply {
                addAll(categoryTags)
                addAll(sectionTags)
            },
            tagGroups = listOf(
                ContentTagGroup(title = "分類", tags = categoryTags, isExclusive = true),
                ContentTagGroup(title = "分區", tags = sectionTags, isExclusive = true),
            ),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page < 1) {
            return emptyList()
        }
        val url = buildListUrl(page, order, filter)
        val doc = fetchDocument(url)
        val list = findListContainer(doc)
        if (list == null) {
            if (isNormalEmptyListPage(doc)) {
                return emptyList()
            }
            throw ParseException("页面缺少小说列表", url)
        }
        val pagination = parsePagination(doc)
        if (page > 1 && pagination == null) {
            return emptyList()
        }
        if (pagination != null) {
            val activePage = pagination.activePage
            val maxPage = pagination.maxPage
            if (activePage != null && activePage != page) {
                return emptyList()
            }
            if (maxPage != null && page > maxPage) {
                return emptyList()
            }
            if (page > 1 && activePage == null && maxPage == null) {
                return emptyList()
            }
        }
        val anchors = list.select("li").flatMap { it.select("a[href]") }
            .ifEmpty { list.select("a[href]") }
        return anchors.mapNotNull { anchor ->
            val href = normalizeContentHref(anchor.attr("href")) ?: return@mapNotNull null
            val title = anchor.text().replace(REGEX_WHITESPACE, " ").trim()
            if (title.isEmpty()) {
                return@mapNotNull null
            }
            Content(
                id = generateUid(href),
                title = title,
                altTitles = emptySet(),
                url = href,
                publicUrl = href.toAbsoluteUrl(domain),
                rating = RATING_UNKNOWN,
                contentRating = ContentRating.ADULT,
                coverUrl = null,
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                source = source,
            )
        }
    }

    override suspend fun getDetails(manga: Content): Content {
        val url = absoluteSiteUrl(manga.url)
        val doc = fetchDocument(url)
        val rawTitle = parsePageTitle(doc)
        val title = rawTitle?.let(::cleanTitle)?.takeIf { it.isNotEmpty() } ?: manga.title
        val contentElement = doc.selectFirst("#content.reader") ?: doc.selectFirst("#content")
        if (contentElement != null) {
            val relativeUrl = normalizeSitePath(manga.url) ?: normalizeSitePath(url) ?: manga.url
            val authors = linkedSetOf<String>()
            parseAuthorFromText(rawTitle)?.let { authors += it }
            val chapters = listOf(
                ContentChapter(
                    id = generateUid(relativeUrl),
                    title = title,
                    number = 1f,
                    volume = 0,
                    url = relativeUrl,
                    scanlator = null,
                    uploadDate = 0L,
                    branch = null,
                    source = source,
                ),
            )
            return manga.copy(
                title = title,
                contentRating = ContentRating.ADULT,
                tags = parseDetailTags(doc).ifEmpty { manga.tags },
                authors = authors.ifEmpty { manga.authors },
                chapters = chapters,
                source = source,
            )
        }
        val list = findChapterList(doc) ?: throw ParseException("目录页缺少章节列表", url)
        val chapters = mutableListOf<ContentChapter>()
        val authors = linkedSetOf<String>()
        parseAuthorFromText(rawTitle)?.let { authors += it }
        for (anchor in list.select("a[href]")) {
            val href = normalizeReaderHref(anchor.attr("href")) ?: continue
            val rawText = anchor.text().replace(REGEX_WHITESPACE, " ").trim()
            if (rawText.isEmpty()) {
                continue
            }
            parseAuthorFromText(rawText)?.let { authors += it }
            val chapterTitle = cleanTitle(rawText)
            if (chapterTitle.isEmpty()) {
                continue
            }
            chapters += ContentChapter(
                id = generateUid(href),
                title = chapterTitle,
                number = (chapters.size + 1).toFloat(),
                volume = 0,
                url = href,
                scanlator = null,
                uploadDate = 0L,
                branch = null,
                source = source,
            )
        }
        if (chapters.isEmpty()) {
            throw ParseException("目录页缺少章节列表", url)
        }
        return manga.copy(
            title = title,
            contentRating = ContentRating.ADULT,
            authors = authors.ifEmpty { manga.authors },
            chapters = chapters,
            source = source,
        )
    }

    override suspend fun getChapterContent(chapter: ContentChapter): NovelChapterContent? {
        val url = absoluteSiteUrl(chapter.url)
        val doc = fetchDocument(url)
        doc.outputSettings().prettyPrint(false)
        val container = doc.selectFirst("#content.reader") ?: doc.selectFirst("#content")
            ?: throw ParseException("章节页缺少正文内容", url)
        container.select("script,style,iframe,object,embed,form,svg,meta,.d-none,[hidden]").remove()
        for (el in container.select("[style]").toList()) {
            val style = el.attr("style").replace(REGEX_WHITESPACE, "").lowercase()
            if (style.contains("display:none") || style.contains("visibility:hidden")) {
                el.remove()
            }
        }
        for (el in listOf(container) + container.select("*")) {
            for (key in el.attributes().asList().map { it.key }) {
                if (key.startsWith("on", ignoreCase = true)) {
                    el.removeAttr(key)
                } else if (key != "href") {
                    val value = el.attr(key)
                    val cleaned = value.sanitizeControlChars()
                    if (cleaned != value) {
                        el.attr(key, cleaned)
                    }
                }
            }
        }
        for (anchor in container.select("a[href]")) {
            // 先去控制字符与空白，拦掉 jav\tascript: 等变体，再只放行相对路径和 http/https。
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
        val images = mutableListOf<NovelChapterContent.NovelImage>()
        for (img in container.select("img").toList()) {
            val rawSrc = img.attr("src").trim()
            if (rawSrc.isEmpty()) {
                img.remove()
                continue
            }
            val cleanedSrc = rawSrc.filter { !it.isForbiddenControl() && it != ' ' }
            val isHttp = cleanedSrc.startsWith("http://", ignoreCase = true) ||
                cleanedSrc.startsWith("https://", ignoreCase = true)
            if (cleanedSrc.isEmpty() || !isHttp) {
                img.remove()
                continue
            }
            img.attr("src", cleanedSrc)
            img.attr("referrerpolicy", "no-referrer")
            images += NovelChapterContent.NovelImage(
                url = cleanedSrc,
                headers = mapOf("Referer" to "https://$domain/"),
            )
        }
        sanitizeTextNodes(container)
        val html = buildChapterHtml(chapter.title, container.html())
        return NovelChapterContent(html = html, images = images)
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val content = getChapterContent(chapter)
            ?: throw ParseException("章节正文为空", absoluteSiteUrl(chapter.url))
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
        } catch (e: HttpStatusException) {
            if (isBlockedUrl(url) || e.message.orEmpty().contains(BLOCK_MARKER, ignoreCase = true)) {
                throw ParseException("访问被反爬页面拦截 https://goto2.cc/block", url, e)
            }
            throw e
        }
        val statusCode = response.code
        val visitedUrls = generateSequence(response) { it.priorResponse }
            .map { it.request.url.toString() }
            .toList()
        val doc = response.parseHtml()
        val finalUrl = doc.location()
        val blocked = visitedUrls.any(::isBlockedUrl) ||
            isBlockedUrl(finalUrl) ||
            isBlockedUrl(url) ||
            hasBlockMarker(doc)
        if (blocked) {
            val detail = if (finalUrl.isNotBlank() && finalUrl != url) "，最终地址: $finalUrl" else ""
            throw ParseException("访问被反爬页面拦截 https://goto2.cc/block$detail", url)
        }
        if (statusCode !in 200..299) {
            throw ParseException("HTTP $statusCode", url)
        }
        return doc
    }

    /**
     * 短篇路径（分类、关键词、`/article/index`）忽略排序参数，[order] 仅在长篇列表生效。
     */
    private fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val categoryId = filter.tags.firstNotNullOfOrNull { categoryIdFromTagKey(it.key) }
        val keyword = filter.tags.firstNotNullOfOrNull { keywordFromTagKey(it.key) }
        val query = filter.query?.trim()?.takeIf { it.isNotEmpty() }
        val hasSectionShort = filter.tags.any { it.key == SECTION_SHORT_KEY }
        val hasSectionLong = filter.tags.any { it.key == SECTION_LONG_KEY }
        val isShort = categoryId != null || keyword != null || (hasSectionShort && !hasSectionLong)
        return if (isShort) {
            buildShortUrl(page, categoryId, keyword, query)
        } else {
            buildLongUrl(page, order, query)
        }
    }

    private fun buildLongUrl(page: Int, order: SortOrder, query: String?): String {
        val base = "https://$domain"
        val sort = sortCode(order)
        return if (query != null) {
            "$base/?q=${query.urlEncoded()}&page=$page&per-page=$PAGE_SIZE&sort=$sort"
        } else {
            "$base/?page=$page&per-page=$PAGE_SIZE&sort=$sort"
        }
    }

    /**
     * 站点短篇路径（分类、关键词、`/article/index`）不接受 `sort`，因此不接收排序参数。
     */
    private fun buildShortUrl(page: Int, categoryId: String?, keyword: String?, query: String?): String {
        val base = "https://$domain"
        val path = when {
            keyword != null -> "/k/${keyword.urlPathEncoded()}"
            categoryId != null -> "/category/$categoryId"
            else -> "/article/index"
        }
        val params = buildList {
            if (keyword != null && categoryId != null) {
                add("category_id=$categoryId")
            }
            if (query != null) {
                add("q=${query.urlEncoded()}")
            }
            add("page=$page")
            add("per-page=$PAGE_SIZE")
        }
        return "$base$path?${params.joinToString("&")}"
    }

    private fun sortCode(order: SortOrder): String = when (order) {
        SortOrder.RATING -> "score"
        SortOrder.POPULARITY -> "views"
        else -> "modified"
    }

    private fun findListContainer(doc: Document): Element? {
        val scope = doc.selectFirst("main") ?: doc
        return scope.select("ul.list-group").firstOrNull { !isExcludedArea(it) }
    }

    /**
     * 搜索/分类/关键词无命中时，站点仍返回带 `main`、面包屑或搜索表单的正常页面，
     * 只是主列表容器缺失且没有作品条目；此时应视为空结果，而不是结构损坏。
     */
    private fun isNormalEmptyListPage(doc: Document): Boolean {
        val hasPageShell = doc.selectFirst("main") != null ||
            doc.selectFirst("form#keywordForm") != null ||
            doc.selectFirst("form input[name=q], input[name=q]") != null ||
            doc.selectFirst("nav, header, .navbar") != null
        if (!hasPageShell) {
            return false
        }
        val scope = doc.selectFirst("main") ?: doc
        return scope.select("a[href]").none { anchor ->
            !isExcludedArea(anchor) && normalizeContentHref(anchor.attr("href")) != null
        }
    }

    private fun findChapterList(doc: Document): Element? {
        val scope = doc.selectFirst("main") ?: doc
        return scope.select("ul.list-group").firstOrNull { list ->
            !isExcludedArea(list) &&
                list.select("a[href]").any { normalizeReaderHref(it.attr("href")) != null }
        }
    }

    private fun isExcludedArea(el: Element): Boolean =
        generateSequence(el) { it.parent() }.any { node ->
            node.hasClass("bottom-10") ||
                node.id() == "_iconsBottom" ||
                node.tagName() == "footer" ||
                node.tagName() == "aside" ||
                node.hasClass("sidebar") ||
                node.classNames().any { name ->
                    name.contains("recommend", ignoreCase = true) ||
                        name.contains("related", ignoreCase = true)
                }
        }

    private fun parsePagination(doc: Document): Pagination? {
        val nav = doc.selectFirst("ul.pagination") ?: return null
        val activeItem = nav.selectFirst("li.page-item.active, li.active")
        val activeLink = activeItem?.selectFirst("a.page-link, span.page-link, a, span")
        val activePage = parsePageNumber(activeLink?.text()) ?: parsePageNumber(activeItem?.text())
        var maxPage = activePage
        for (item in nav.select("li")) {
            if (item.hasClass("disabled") || item.hasClass("prev") || item.hasClass("next")) {
                continue
            }
            val link = item.selectFirst("a.page-link, span.page-link, a, span") ?: item
            val number = parsePageNumber(link.text())
                ?: link.attrOrNull("href")?.let(::parsePageParam)
                ?: continue
            maxPage = maxOf(maxPage ?: number, number)
        }
        return Pagination(activePage = activePage, maxPage = maxPage)
    }

    private fun parsePageNumber(text: String?): Int? {
        val trimmed = text?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return null
        }
        return trimmed.toIntOrNull() ?: REGEX_DIGITS.find(trimmed)?.value?.toIntOrNull()
    }

    private fun parsePageParam(href: String): Int? {
        val query = href.substringAfter('?', "").substringBefore('#')
        if (query.isEmpty()) {
            return null
        }
        for (part in query.split('&')) {
            val eq = part.indexOf('=')
            if (eq > 0 && part.substring(0, eq) == "page") {
                return part.substring(eq + 1).toIntOrNull()
            }
        }
        return null
    }

    private fun parsePageTitle(doc: Document): String? {
        doc.selectFirst("h1.title")?.textOrNull()?.let { return it }
        doc.selectFirst("h1.d-inline-block")?.textOrNull()?.let { return it }
        return doc.select("h1").firstOrNull { heading ->
            val text = heading.text().trim()
            text.isNotEmpty() && text != "相關搜索" && text != "相關推薦" && text != "搜索結果"
        }?.textOrNull()
    }

    private fun parseDetailTags(doc: Document): Set<ContentTag> {
        val tags = linkedSetOf<ContentTag>()
        val breadcrumb = doc.selectFirst("ol.breadcrumb, .breadcrumb")
        breadcrumb?.select("a[href]")?.forEach { anchor ->
            val path = resolveSiteHref(anchor.attr("href")) ?: return@forEach
            val categoryId = CATEGORY_PATH_REGEX.find(path)?.groupValues?.get(1) ?: return@forEach
            val title = anchor.text().replace(REGEX_WHITESPACE, " ").trim()
            if (title.isNotEmpty()) {
                tags += ContentTag(title = title, key = "$CATEGORY_PREFIX$categoryId", source = source)
            }
        }
        doc.select("a.tag[href]").forEach { anchor ->
            val path = resolveSiteHref(anchor.attr("href")) ?: return@forEach
            val keyword = parseKeywordPath(path) ?: return@forEach
            val title = anchor.text().replace(REGEX_WHITESPACE, " ").trim().ifEmpty { keyword }
            tags += ContentTag(title = title, key = "$KEYWORD_PREFIX$keyword", source = source)
        }
        return tags
    }

    private fun parseKeywordPath(path: String): String? {
        val pathOnly = path.substringBefore('?').substringBefore('#')
        if (!pathOnly.startsWith("/k/")) {
            return null
        }
        val segment = pathOnly.removePrefix("/k/").substringBefore('/')
        if (segment.isEmpty()) {
            return null
        }
        return runCatching { segment.urlDecode() }.getOrDefault(segment).takeIf { it.isNotBlank() }
    }

    private fun parseAuthorFromText(text: String?): String? {
        val raw = text ?: return null
        return REGEX_AUTHOR.find(raw)?.groupValues?.get(1)?.replace(REGEX_WHITESPACE, " ")?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    private fun cleanTitle(raw: String): String {
        val normalized = raw.replace(REGEX_WHITESPACE, " ").trim()
        return normalized.replace(REGEX_TITLE_AUTHOR_SUFFIX, "").trim().ifEmpty { normalized }
    }

    private fun sanitizeTextNodes(node: Node) {
        for (child in node.childNodes().toList()) {
            if (child is TextNode) {
                val original = child.wholeText
                val cleaned = original.sanitizeControlChars()
                if (cleaned != original) {
                    child.text(cleaned)
                }
            } else {
                sanitizeTextNodes(child)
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
        val pageTitle = title?.sanitizeControlChars()?.trim().orEmpty()
        if (pageTitle.isNotEmpty()) {
            append("<h1>").append(pageTitle.escapeHtml()).append("</h1>")
        }
        append(contentHtml.sanitizeControlChars())
        append("</body></html>")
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

    private fun categoryIdFromTagKey(key: String): String? {
        val raw = if (key.startsWith(CATEGORY_PREFIX)) {
            key.removePrefix(CATEGORY_PREFIX)
        } else {
            key
        }
        return raw.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    }

    private fun keywordFromTagKey(key: String): String? {
        if (key.startsWith(CATEGORY_PREFIX) || key.startsWith(SECTION_PREFIX)) {
            return null
        }
        if (key.startsWith(KEYWORD_PREFIX)) {
            return key.removePrefix(KEYWORD_PREFIX).takeIf { it.isNotBlank() }
        }
        if (key.all(Char::isDigit)) {
            return null
        }
        return key.takeIf { it.isNotBlank() }
    }

    private fun normalizeContentHref(raw: String): String? =
        normalizeSitePath(raw)?.takeIf { CONTENT_PATH_REGEX.matches(it) }

    private fun normalizeReaderHref(raw: String): String? =
        normalizeSitePath(raw)?.takeIf { READER_PATH_REGEX.matches(it) }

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

    private fun absoluteSiteUrl(raw: String): String {
        val path = normalizeSitePath(raw)
        return if (path != null) {
            "https://$domain$path"
        } else {
            raw.trim().toAbsoluteUrl(domain)
        }
    }

    private fun isSiteHost(host: String): Boolean {
        val normalized = host.lowercase().removePrefix("www.")
        val current = domain.lowercase().removePrefix("www.")
        return normalized == current || normalized == "book18.org"
    }

    private fun isBlockedUrl(url: String): Boolean {
        if (url.isEmpty()) {
            return false
        }
        if (url.contains(BLOCK_MARKER, ignoreCase = true)) {
            return true
        }
        val parsed = url.toHttpUrlOrNull() ?: return false
        return parsed.host.equals("goto2.cc", ignoreCase = true) ||
            parsed.host.endsWith(".goto2.cc", ignoreCase = true)
    }

    private fun hasBlockMarker(doc: Document): Boolean {
        val clone = doc.clone()
        var unguardedScriptMarker = false
        for (script in clone.select("script")) {
            val data = script.data()
            if (data.contains(BLOCK_MARKER, ignoreCase = true)) {
                // 正常书页也内嵌了一段 goto2.cc/block 反爬脚本，但只在镜像域名 143e.com
                // 下才跳转；按平衡花括号剔除这种带 location.host 守卫的分支后再判断，
                // 避免嵌套花括号或字符串中的 `}` 截断扫描而误报。
                val unguarded = stripHostGuardedBlocks(data)
                if (unguarded.contains(BLOCK_MARKER, ignoreCase = true)) {
                    unguardedScriptMarker = true
                }
            }
            script.remove()
        }
        return unguardedScriptMarker || clone.html().contains(BLOCK_MARKER, ignoreCase = true)
    }

    private fun stripHostGuardedBlocks(source: String): String {
        val result = StringBuilder(source.length)
        var cursor = 0
        while (cursor < source.length) {
            val match = REGEX_HOST_GUARD_START.find(source, cursor)
            if (match == null) {
                result.append(source, cursor, source.length)
                break
            }
            result.append(source, cursor, match.range.first)
            val end = findMatchingBrace(source, match.range.last)
            if (end == null) {
                result.append(source, match.range.first, source.length)
                break
            }
            cursor = end
        }
        return result.toString()
    }

    private fun findMatchingBrace(source: String, openBraceIndex: Int): Int? {
        var depth = 0
        var i = openBraceIndex
        var quote: Char? = null
        var lineComment = false
        var blockComment = false
        while (i < source.length) {
            val ch = source[i]
            val next = source.getOrNull(i + 1)
            if (lineComment) {
                if (ch == '\n' || ch == '\r') {
                    lineComment = false
                }
                i++
                continue
            }
            if (blockComment) {
                if (ch == '*' && next == '/') {
                    blockComment = false
                    i += 2
                } else {
                    i++
                }
                continue
            }
            if (quote != null) {
                when {
                    ch == '\\' -> i += 2
                    ch == quote -> {
                        quote = null
                        i++
                    }
                    else -> i++
                }
                continue
            }
            when {
                ch == '/' && next == '/' -> {
                    lineComment = true
                    i += 2
                }
                ch == '/' && next == '*' -> {
                    blockComment = true
                    i += 2
                }
                ch == '\'' || ch == '"' || ch == '`' -> {
                    quote = ch
                    i++
                }
                ch == '{' -> {
                    depth++
                    i++
                }
                ch == '}' -> {
                    depth--
                    if (depth == 0) {
                        return i + 1
                    }
                    i++
                }
                else -> i++
            }
        }
        return null
    }

    private fun String.urlPathEncoded(): String = urlEncoded().replace("+", "%20")

    private fun String.toDataUrl(): String {
        val encoded = context.encodeBase64(toByteArray(StandardCharsets.UTF_8))
        return "data:text/html;charset=utf-8;base64,$encoded"
    }

    private data class Pagination(val activePage: Int?, val maxPage: Int?)

    private companion object {
        const val PAGE_SIZE = 50
        const val CATEGORY_PREFIX = "category:"
        const val KEYWORD_PREFIX = "keyword:"
        const val SECTION_PREFIX = "section:"
        const val SECTION_SHORT_KEY = "section:short"
        const val SECTION_LONG_KEY = "section:long"
        const val BLOCK_MARKER = "goto2.cc/block"

        val REGEX_WHITESPACE = Regex("""\s+""")
        val REGEX_DIGITS = Regex("""\d+""")
        val REGEX_SCHEME = Regex("""^\w[\w+.-]*:""")
        val REGEX_AUTHOR = Regex("""作者\s*[:：]\s*(.+)""")
        val REGEX_TITLE_AUTHOR_SUFFIX = Regex("""\s*作者\s*[:：].*$""")
        val REGEX_HOST_GUARD_START = Regex(
            """if\s*\(\s*(?:(?:window\.)?location\.(?:host|hostname)\s*===?\s*["']143e\.com["']""" +
                """|["']143e\.com["']\s*===?\s*(?:window\.)?location\.(?:host|hostname))\s*\)\s*\{""",
            RegexOption.IGNORE_CASE,
        )
        val CONTENT_PATH_REGEX = Regex("""^/(?:chapters/[^/]+|article/\d+)$""")
        val READER_PATH_REGEX = Regex("""^/\d+$""")
        val CATEGORY_PATH_REGEX = Regex("""^/category/(\d+)(?:/|$)""")

        /** 站点侧栏 28 个真实分类（2026-12 实测顺序与标题）。 */
        val CATEGORIES = listOf(
            "15" to "都市激情",
            "6" to "家庭亂倫",
            "18" to "人妻交換",
            "17" to "另類小說",
            "16" to "校園春色",
            "4" to "學生校園",
            "23" to "亂倫文學",
            "11" to "人妻熟女",
            "5" to "都市生活",
            "25" to "人妻文學",
            "21" to "另類文學",
            "7" to "強暴虐待",
            "13" to "動漫改編",
            "9" to "武俠科幻",
            "12" to "名人明星",
            "8" to "變身系列",
            "10" to "經驗故事",
            "14" to "另類其它",
            "22" to "學園文學",
            "24" to "短篇文學",
            "31" to "性知識",
            "27" to "制服文學",
            "28" to "正妹文學",
            "26" to "武俠文學",
            "30" to "異國文學",
            "20" to "未分類文章",
            "29" to "3P文學",
            "19" to "亂倫文章",
        )
    }
}
