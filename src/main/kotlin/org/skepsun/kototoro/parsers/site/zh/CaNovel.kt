package org.skepsun.kototoro.parsers.site.zh

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
 * CA情色小说（canovel.com）—— 匿名可访问的 WordPress 成人小说站，无账号体系。
 *
 * 站点协议（2026-12 实测）：
 * - 列表：首页 `/`、`/page/{n}`，分类 `/article/category/{slug}`、标签 `/article/tag/{slug}`，
 *   均 20 条/页，卡片为 `article.grid-item`，标题在 `h2.post-title.entry-title > a[rel=bookmark]`。
 * - 搜索：`/?s={query}`，搜索页第 n 页为 `/page/{n}?s=...`；与分类、标签、排序可组合。
 * - 筛选：WordPress 主查询参数 `category_name`、`tag` 支持多值逗号分隔（组内 OR）；
 *   分类与标签、搜索之间为 AND；不支持排除参数。
 * - 排序：默认 `orderby=date&order=desc`（最新发布）；站点支持 date / modified / title 的升序与
 *   降序，无评论/评分排序，故不暴露 POPULARITY / RATING。
 * - 详情：`/article/{id}`，标题 `h1.post-title.entry-title`，分类在 `ul.meta-single`，
 *   标签在 `p.post-tags`；正文在 `.entry-inner`，内嵌随机 class 的 JuicyAds 广告、sponsor 区块、
 *   隐藏节点与 `canovel.com` 内联水印。
 * - 多页正文：长文在 `.entry-inner` 内分页（`/article/{id}/{page}`），每页对应一个章节。
 */
@ContentSourceParser("CANOVEL", "CA情色小说", "zh", type = ContentType.HENTAI_NOVEL)
internal class CaNovel(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.CANOVEL, pageSize = PAGE_SIZE) {

    override val configKeyDomain = ConfigKey.Domain("canovel.com", "www.canovel.com")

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
            isMultipleTagsSupported = true,
            isTagsExclusionSupported = false,
            isSearchSupported = true,
            isSearchWithFiltersSupported = true,
            isYearSupported = false,
            isYearRangeSupported = false,
            isOriginalLocaleSupported = false,
            isAuthorSearchSupported = false,
        )

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        val categoryTags = CATEGORIES.mapTo(linkedSetOf()) { (slug, title) ->
            ContentTag(title = title, key = "$CATEGORY_PREFIX$slug", source = source)
        }
        val tagTags = TAGS.mapTo(linkedSetOf()) { (slug, title) ->
            ContentTag(title = title, key = "$TAG_PREFIX$slug", source = source)
        }
        return ContentListFilterOptions(
            availableTags = linkedSetOf<ContentTag>().apply {
                addAll(categoryTags)
                addAll(tagTags)
            },
            tagGroups = listOf(
                ContentTagGroup(title = "分類", tags = categoryTags, isExclusive = false),
                ContentTagGroup(title = "標籤", tags = tagTags, isExclusive = false),
            ),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page < 1) {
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
        val posts = findListPosts(doc)
        if (posts.isEmpty()) {
            if (isNotFoundPage(doc) || isNormalEmptyListPage(doc, filter) || page > 1) {
                return emptyList()
            }
            throw ParseException("CA情色小说：列表页缺少小说条目", url)
        }
        val pagination = parsePagination(doc)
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
        } else if (page > 1) {
            return emptyList()
        }
        return posts.mapNotNull { post ->
            val anchor = post.selectFirst("h2.post-title.entry-title > a[rel=bookmark]")
                ?: post.selectFirst("h2.post-title.entry-title > a[href]")
                ?: post.selectFirst("h2.post-title > a[href]")
                ?: post.selectFirst("h2 a[href]")
                ?: return@mapNotNull null
            val path = normalizeArticlePath(anchor.attr("href")) ?: return@mapNotNull null
            val title = normalizeText(anchor.text())
            if (title.isEmpty()) {
                return@mapNotNull null
            }
            val description = post.selectFirst(".entry.excerpt, .entry-summary")
                ?.text()
                ?.let(::normalizeText)
                ?.takeIf { it.isNotEmpty() }
            Content(
                id = generateUid(path),
                title = title,
                altTitles = emptySet(),
                url = path,
                publicUrl = path.toAbsoluteUrl(domain),
                rating = RATING_UNKNOWN,
                contentRating = ContentRating.ADULT,
                coverUrl = null,
                tags = parseCategoryTags(post),
                state = null,
                authors = parseAuthors(post),
                largeCoverUrl = null,
                description = description,
                source = source,
            )
        }
    }

    override suspend fun getDetails(manga: Content): Content {
        val requestedUrl = absoluteSiteUrl(manga.url)
        val doc = fetchDocument(requestedUrl)
        if (isNotFoundPage(doc)) {
            throw NotFoundException("CA情色小说：文章不存在或已下架", requestedUrl)
        }
        val article = findMainArticle(doc)
            ?: throw ParseException("CA情色小说：文章页缺少文章主体", requestedUrl)
        val contentElement = article.selectFirst(".entry-inner")
            ?: doc.selectFirst(".entry.themeform > .entry-inner")
            ?: throw ParseException("CA情色小说：文章页缺少正文", requestedUrl)
        val articlePath = normalizeArticlePath(manga.url)
            ?: normalizeArticlePath(requestedUrl)
            ?: throw ParseException("CA情色小说：无法识别文章地址", requestedUrl)
        val rawTitle = article.selectFirst("h1.post-title.entry-title")?.text()
            ?: doc.selectFirst("h1.post-title.entry-title")?.text()
        val title = rawTitle?.let(::normalizeText)?.takeIf { it.isNotEmpty() } ?: manga.title
        if (title.isBlank()) {
            throw ParseException("CA情色小说：文章标题为空", requestedUrl)
        }
        val totalPages = parseDetailPageCount(article, articlePath)
        val chapters = (1..totalPages).map { page ->
            val chapterUrl = if (page == 1) articlePath else "$articlePath/$page"
            ContentChapter(
                id = generateUid(chapterUrl),
                title = if (totalPages > 1) "第 $page 頁" else title,
                number = page.toFloat(),
                volume = 0,
                url = chapterUrl,
                scanlator = null,
                uploadDate = 0L,
                branch = null,
                source = source,
            )
        }
        val description = doc.selectFirst("meta[name=description]")
            ?.attr("content")
            ?.let(::normalizeText)
            ?.takeIf { it.isNotEmpty() }
            ?: manga.description
        return manga.copy(
            title = title,
            contentRating = ContentRating.ADULT,
            tags = parseDetailTags(doc).ifEmpty { manga.tags },
            authors = parseAuthors(article).ifEmpty { manga.authors },
            description = description,
            chapters = chapters,
            source = source,
        )
    }

    override suspend fun getChapterContent(chapter: ContentChapter): NovelChapterContent? {
        val url = absoluteSiteUrl(chapter.url)
        val doc = fetchDocument(url)
        if (isNotFoundPage(doc)) {
            throw NotFoundException("CA情色小说：章节不存在或已下架", url)
        }
        doc.outputSettings().prettyPrint(false)
        val container = doc.selectFirst("article .entry-inner")
            ?: doc.selectFirst(".entry.themeform > .entry-inner")
            ?: doc.selectFirst(".entry-inner")
            ?: throw ParseException("CA情色小说：章节页缺少正文内容", url)
        container.select(
            "script,style,ins,iframe,object,embed,svg,meta,link,form,nav,noscript,template,canvas,video,audio",
        ).remove()
        removeHiddenElements(container)
        removeAdContainers(container)
        removeComments(container)
        removeEmptyBlocks(container)
        sanitizeAttributes(container)
        val images = sanitizeImages(container)
        sanitizeAnchors(container)
        sanitizeTextNodes(container)
        removeEmptyBlocks(container)
        val html = buildChapterHtml(chapter.title, container.html())
        return NovelChapterContent(html = html, images = images)
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val content = getChapterContent(chapter)
            ?: throw ParseException("CA情色小说：章节正文为空", absoluteSiteUrl(chapter.url))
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
        val response = webClient.httpGet(url, getRequestHeaders())
        return response.parseHtml()
    }

    private fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val query = filter.query?.trim()?.takeIf { it.isNotEmpty() }
        val categories = filter.tags
            .mapNotNull { tag ->
                tag.key.removePrefix(CATEGORY_PREFIX)
                    .takeIf { tag.key.startsWith(CATEGORY_PREFIX) && it.isNotBlank() }
            }
            .distinct()
            .sorted()
        val tags = filter.tags
            .mapNotNull { tag ->
                tag.key.removePrefix(TAG_PREFIX)
                    .takeIf { tag.key.startsWith(TAG_PREFIX) && it.isNotBlank() }
            }
            .distinct()
            .sorted()
        val base = "https://$domain"
        val homePath = if (page > 1) "/page/$page" else "/"
        val path = when {
            categories.size == 1 -> {
                "/article/category/${categories[0].urlPathEncoded()}" + pageSuffix(page)
            }
            categories.size > 1 -> homePath
            tags.size == 1 -> {
                "/article/tag/${tags[0].urlPathEncoded()}" + pageSuffix(page)
            }
            else -> homePath
        }
        val params = buildList {
            if (query != null) {
                add("s=${query.urlEncoded()}")
            }
            if (categories.size > 1) {
                add("category_name=${categories.joinToString(",") { it.urlEncoded() }}")
            }
            if (tags.isNotEmpty() && !(categories.isEmpty() && tags.size == 1)) {
                add("tag=${tags.joinToString(",") { it.urlEncoded() }}")
            }
            sortParameters(order)?.let { (by, direction) ->
                add("orderby=$by")
                add("order=$direction")
            }
        }
        return if (params.isEmpty()) "$base$path" else "$base$path?${params.joinToString("&")}"
    }

    private fun pageSuffix(page: Int): String = if (page > 1) "/page/$page" else ""

    private fun sortParameters(order: SortOrder): Pair<String, String>? = when (order) {
        SortOrder.NEWEST -> null
        SortOrder.NEWEST_ASC -> "date" to "asc"
        SortOrder.UPDATED -> "modified" to "desc"
        SortOrder.UPDATED_ASC -> "modified" to "asc"
        SortOrder.ALPHABETICAL -> "title" to "asc"
        SortOrder.ALPHABETICAL_DESC -> "title" to "desc"
        else -> null
    }

    private fun findListPosts(doc: Document): List<Element> {
        val scope = doc.selectFirst("main") ?: doc
        return scope.select("article.grid-item").filter { !isExcludedArea(it) }
    }

    private fun isExcludedArea(el: Element): Boolean =
        generateSequence(el) { it.parent() }.any { node ->
            node.tagName() == "footer" ||
                node.tagName() == "aside" ||
                node.hasClass("sidebar") ||
                node.id() == "sidebar" ||
                node.classNames().any { name ->
                    name.contains("recommend", ignoreCase = true) ||
                        name.contains("related", ignoreCase = true)
                }
        }

    private fun isExpectedEmptyArchive(doc: Document): Boolean {
        val heading = normalizeText(doc.selectFirst("h1")?.text().orEmpty())
        return heading.startsWith("Category:", ignoreCase = true) ||
            heading.startsWith("Tagged:", ignoreCase = true) ||
            heading.contains("Search results", ignoreCase = true) ||
            heading.contains("搜尋結果")
    }

    private fun isNormalEmptyListPage(doc: Document, filter: ContentListFilter): Boolean {
        if (isExpectedEmptyArchive(doc)) {
            return true
        }
        if (filter.query.isNullOrBlank()) {
            return false
        }
        val hasSearchShell = doc.selectFirst("form.search-form") != null ||
            doc.selectFirst("input[name=s]") != null
        return hasSearchShell && doc.selectFirst("nav.pagination") == null
    }

    private fun isNotFoundPage(doc: Document): Boolean {
        val heading = normalizeText(doc.selectFirst("h1")?.text().orEmpty()).lowercase()
        val title = normalizeText(doc.title()).lowercase()
        return heading.contains("error 404") ||
            heading.contains("page not found") ||
            title.contains("找不到符合條件的頁面")
    }

    private fun parsePagination(doc: Document): Pagination? {
        val nav = doc.selectFirst("nav.pagination .wp-pagenavi")
            ?: doc.selectFirst(".wp-pagenavi")
            ?: return null
        val pageInfo = PAGE_INFO_REGEX.find(nav.selectFirst("span.pages")?.text().orEmpty())
        var activePage = pageInfo?.groupValues?.get(1)?.toIntOrNull()
        var maxPage = pageInfo?.groupValues?.get(2)?.toIntOrNull()
        nav.selectFirst("span.current")?.text()?.trim()?.toIntOrNull()?.let { activePage = it }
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

    private fun findMainArticle(doc: Document): Element? {
        val title = doc.selectFirst("h1.post-title.entry-title")
        if (title != null) {
            var node: Element? = title
            while (node != null) {
                if (node.tagName().equals("article", ignoreCase = true)) {
                    return node
                }
                node = node.parent()
            }
        }
        return doc.select("article").firstOrNull { article ->
            !isExcludedArea(article) &&
                !article.hasClass("grid-item") &&
                article.selectFirst(".entry-inner") != null
        }
    }

    private fun parseDetailPageCount(article: Element, articlePath: String): Int {
        val nav = article.selectFirst(".entry-inner .wp-pagenavi")
            ?: article.selectFirst(".entry-inner nav.pagination")
            ?: return 1
        DETAIL_TOTAL_PAGES_REGEX.find(nav.selectFirst(".pages")?.text().orEmpty())
            ?.groupValues
            ?.get(1)
            ?.toIntOrNull()
            ?.let { return it.coerceAtLeast(1) }
        val articleId = ARTICLE_PATH_REGEX.find(articlePath)?.groupValues?.get(1)
        var maxPage = 1
        for (anchor in nav.select("a[href]")) {
            val path = resolveSiteHref(anchor.attr("href")) ?: continue
            val match = ARTICLE_PATH_REGEX.find(path) ?: continue
            if (articleId != null && match.groupValues[1] != articleId) {
                continue
            }
            val number = match.groupValues[2].toIntOrNull() ?: continue
            if (number > maxPage) {
                maxPage = number
            }
        }
        return maxPage
    }

    private fun parseDetailTags(doc: Document): Set<ContentTag> {
        val tags = linkedSetOf<ContentTag>()
        for (anchor in doc.select(".meta-single li.category a[href]")) {
            val path = resolveSiteHref(anchor.attr("href")) ?: continue
            val slug = CATEGORY_PATH_REGEX.find(path)?.groupValues?.get(1) ?: continue
            val decodedSlug = decodeSlug(slug)
            val title = normalizeText(anchor.text()).ifEmpty { decodedSlug }
            tags += ContentTag(title = title, key = "$CATEGORY_PREFIX$decodedSlug", source = source)
        }
        val tagContainer = doc.selectFirst("p.post-tags") ?: doc.selectFirst(".post-tags")
        if (tagContainer != null) {
            for (anchor in tagContainer.select("a[href]")) {
                val path = resolveSiteHref(anchor.attr("href")) ?: continue
                val slug = TAG_PATH_REGEX.find(path)?.groupValues?.get(1) ?: continue
                val decodedSlug = decodeSlug(slug)
                val title = normalizeText(anchor.text()).ifEmpty { decodedSlug }
                tags += ContentTag(title = title, key = "$TAG_PREFIX$decodedSlug", source = source)
            }
        }
        return tags
    }

    private fun parseCategoryTags(scope: Element): Set<ContentTag> {
        val tags = linkedSetOf<ContentTag>()
        for (anchor in scope.select("a[href]")) {
            if (anchor.attr("rel").split(' ').none { it == "category" } &&
                !anchor.attr("href").contains("/article/category/")
            ) {
                continue
            }
            val path = resolveSiteHref(anchor.attr("href")) ?: continue
            val slug = CATEGORY_PATH_REGEX.find(path)?.groupValues?.get(1) ?: continue
            val decodedSlug = decodeSlug(slug)
            val title = normalizeText(anchor.text()).ifEmpty { decodedSlug }
            tags += ContentTag(title = title, key = "$CATEGORY_PREFIX$decodedSlug", source = source)
        }
        return tags
    }

    private fun parseAuthors(scope: Element): Set<String> {
        val authors = linkedSetOf<String>()
        for (anchor in scope.select(
            ".post-byline .fn a[rel=author], .post-byline .fn a, .post-byline a[rel=author]",
        )) {
            val name = normalizeText(anchor.text())
            if (name.isNotEmpty()) {
                authors += name
            }
        }
        if (authors.isEmpty()) {
            val fallback = scope.selectFirst(".post-byline .fn")?.text()
                ?.let(::normalizeText)
                ?.takeIf { it.isNotEmpty() }
            if (fallback != null) {
                authors += fallback
            }
        }
        return authors
    }

    private fun removeHiddenElements(container: Element) {
        val hidden = container.select("*").filter { el ->
            val style = el.attr("style").replace(REGEX_WHITESPACE, "").lowercase()
            el.hasAttr("hidden") ||
                style.contains("display:none") ||
                style.contains("visibility:hidden") ||
                el.classNames().any {
                    it == "d-none" || it == "hidden" || it == "screen-reader-text" || it == "sr-only"
                } ||
                (el.tagName() == "span" && el.id().startsWith("more-"))
        }
        hidden.forEach { it.remove() }
    }

    private fun removeAdContainers(container: Element) {
        val markers = container.select("*").filter { el ->
            if (el === container) {
                return@filter false
            }
            val identifiers = (el.classNames().joinToString(" ") + " " + el.id()).lowercase()
            val isSponsor = identifiers.contains("sponsor") ||
                identifiers.contains("adsbyjuicy") ||
                identifiers.contains("juicyads")
            val text = normalizeText(el.text())
            val lowerText = text.lowercase()
            val isAdText = text.length < 200 && (
                lowerText.startsWith("txtads") ||
                    lowerText.contains("adsbyjuicy") ||
                    lowerText.contains("adzone") ||
                    lowerText.contains("poweredby.jads.co")
                )
            isSponsor || isAdText
        }
        markers.forEach { it.remove() }
    }

    private fun removeComments(node: Node) {
        for (child in node.childNodes().toList()) {
            when (child) {
                is Comment -> child.remove()
                is Element -> removeComments(child)
            }
        }
    }

    private fun removeEmptyBlocks(container: Element) {
        var changed = true
        while (changed) {
            changed = false
            for (el in container.select("div, p, span, section, article, header, footer").toList()) {
                if (el.selectFirst("img, br, hr") == null && normalizeText(el.text()).isEmpty()) {
                    el.remove()
                    changed = true
                }
            }
        }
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
            else -> return null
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

    private fun normalizeArticlePath(raw: String): String? {
        val path = normalizeSitePath(raw) ?: return null
        val match = ARTICLE_PATH_REGEX.find(path) ?: return null
        return "/article/${match.groupValues[1]}"
    }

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
        return normalized == current || normalized == "canovel.com"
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
        const val PAGE_SIZE = 20
        const val CATEGORY_PREFIX = "category:"
        const val TAG_PREFIX = "tag:"

        val CATEGORY_PATH_REGEX = Regex("""^/article/category/([^/]+)/?$""")
        val TAG_PATH_REGEX = Regex("""^/article/tag/([^/]+)/?$""")
        val ARTICLE_PATH_REGEX = Regex("""^/article/(\d+)(?:/(\d+))?/?$""")
        val PAGE_PATH_REGEX = Regex("""/page/(\d+)(?:/|$)""")
        val PAGE_INFO_REGEX = Regex("""第\s*(\d+)\s*頁\s*/\s*共\s*(\d+)\s*頁""")
        val DETAIL_TOTAL_PAGES_REGEX = Regex("""共\s*(\d+)\s*頁""")
        val REGEX_WHITESPACE = Regex("""\s+""")
        val REGEX_SCHEME = Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*:""")
        val WATERMARK_REGEX = Regex("""(?i)(?:https?://)?(?:www\.)?canovel\.com/?""")

        val ALLOWED_ATTRIBUTES = mapOf(
            "a" to setOf("href", "title"),
            "img" to setOf("src", "alt", "title", "width", "height"),
            "td" to setOf("colspan", "rowspan"),
            "th" to setOf("colspan", "rowspan"),
        )

        // 2026-12 首页侧栏真实分类（slug, 显示名）与标签云（slug, 显示名）。
        val CATEGORIES = listOf(
            "亂倫小說" to "亂倫小說",
            "人妻熟女" to "人妻熟女",
            "古典武俠" to "古典武俠",
            "同志小說" to "同志小說",
            "名人明星" to "名人明星",
            "外國翻譯" to "外國翻譯",
            "強暴虐待" to "強暴虐待",
            "uncategorized" to "未分類",
            "校園師生" to "校園師生",
            "都市小品" to "都市小品",
        )

        val TAGS = listOf(
            "3p" to "3P",
            "亂倫" to "亂倫",
            "人妻" to "人妻",
            "伴侶交換" to "伴侶交換",
            "偷情" to "偷情",
            "偷窺" to "偷窺",
            "兄妹" to "兄妹",
            "口交" to "口交",
            "同事" to "同事",
            "同性" to "同性",
            "女兒" to "女兒",
            "女友" to "女友",
            "奴隸" to "奴隸",
            "妓女" to "妓女",
            "姐姐" to "姐姐",
            "姐弟" to "姐弟",
            "媽媽" to "媽媽",
            "嫂嫂" to "嫂嫂",
            "學生" to "學生",
            "學生妹" to "學生妹",
            "家庭" to "家庭",
            "少女" to "少女",
            "強" to "強",
            "待" to "待",
            "捆綁" to "捆綁",
            "換妻" to "換妻",
            "校園" to "校園",
            "武俠" to "武俠",
            "母子" to "母子",
            "淫蕩" to "淫蕩",
            "熟女" to "熟女",
            "父女" to "父女",
            "爸爸" to "爸爸",
            "美女" to "美女",
            "老婆" to "老婆",
            "老師" to "老師",
            "肛交" to "肛交",
            "處女" to "處女",
            "處男" to "處男",
            "變態" to "變態",
            "豔遇" to "豔遇",
            "車廂" to "車廂",
            "輪" to "輪",
            "辦公室" to "辦公室",
            "迷" to "迷",
        )
    }
}
