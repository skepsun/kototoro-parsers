package org.skepsun.kototoro.parsers.site.all

import okhttp3.Headers
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentSourceParser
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
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentTagGroup
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import org.skepsun.kototoro.parsers.util.parseHtml
import org.skepsun.kototoro.parsers.util.src
import org.skepsun.kototoro.parsers.util.toAbsoluteUrl
import org.skepsun.kototoro.parsers.util.toAbsoluteUrlOrNull
import org.skepsun.kototoro.parsers.util.json.toJSONObjectOrNull
import org.skepsun.kototoro.parsers.util.json.unescapeJson
import org.skepsun.kototoro.parsers.util.urlEncoded
import java.util.EnumSet

/**
 * HentaiEra（hentaiera.com）成人漫画站点。
 *
 * 站点能力：
 * - 列表/分类/标签页每页 25 条，首页排序（NEWEST）为 `/`，分类/标签页为 `/<section>/<slug>/`，
 *   分页统一使用 `?page=N`；搜索页每页 20 条，使用 `key` 参数，并与排序和分类/语言标志位组合。
 * - 排序：站点提供 Latest（`lt=1`）、Popular（`pp=1`）、Downloaded（`dl=1`）与 Top Rated（`tr=1`）。
 *   [SortOrder] 没有下载量枚举（`ADDED` 是收藏/添加时间），因此只暴露 NEWEST / POPULARITY / RATING。
 * - 搜索：`key` 支持空格分隔的 AND 关键词；分类（`mg/dj/ws/is/ac/gc`）与站点搜索框的 7 种语言
 *   （`en/jp/es/fr/kr/de/ru`）可随搜索提交。`misc` 分类是站点搜索的残差类别（全部置 0 得到），
 *   选择其他分类时站点仍会包含该残差类别。搜索表单没有 translated/speechless/chinese 等标志位，
 *   这类语言只能用于无关键字的分类/标签浏览，无法与关键字精确组合。无关键字时标签/分类/语言走
 *   taxonomy 路由；分类/语言的 RATING 排序改走带标志位的搜索，其余 taxonomy 的 RATING 排序使用
 *   标签显示名作为搜索关键字近似（taxonomy 页本身只有 Latest/Popular 两种排序）。当所选语言/分类
 *   不在搜索标志位支持范围内，或标签名不含可用于搜索的字母数字时，RATING 安全回退到对应 taxonomy
 *   的 Latest 列表页，避免给用户抛出排序死路。
 * - 详情/图片：详情页隐藏字段提供图片服务器、目录、ID 和页数，底部 `g_th` 脚本提供每页扩展名与尺寸；
 *   图片 URL 按 `https://m<load_server>.<domain>/<load_dir>/<load_id>/<page>.<ext>` 拼接（domain 会先
 *   去掉 `www.` 前缀），
 *   并通过 [ContentPage.headers] 下发带画廊 Referer 的请求头。防盗链与 UA 均可配置。
 * - 登录：站点有账号体系（收藏/下载/评论），但列表、搜索、详情与图片均可匿名访问，因此不实现登录。
 */
@ContentSourceParser("HENTAIERA", "HentaiEra", type = ContentType.HENTAI_MANGA)
internal class HentaiEra(context: ContentLoaderContext) :
    PagedContentParser(context, ContentParserSource.HENTAIERA, pageSize = 25, searchPageSize = 20) {

    override val configKeyDomain = ConfigKey.Domain("hentaiera.com")

    override val userAgentKey = ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.NEWEST,
        SortOrder.POPULARITY,
        SortOrder.RATING,
    )

    override val defaultSortOrder: SortOrder = SortOrder.NEWEST

    override val filterCapabilities: ContentListFilterCapabilities
        get() = ContentListFilterCapabilities(
            isMultipleTagsSupported = false,
            isTagsExclusionSupported = false,
            isSearchSupported = true,
            isSearchWithFiltersSupported = true,
            isYearSupported = false,
            isYearRangeSupported = false,
            isAuthorSearchSupported = false,
            isOriginalLocaleSupported = false,
        )

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
        .set("Referer", "https://$domain/")
        .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
        .set("Accept-Language", "en-US,en;q=0.9")
        .build()

    override suspend fun getFilterOptions(): ContentListFilterOptions {
        // Static curated lists keep getFilterOptions deterministic and offline-safe. The site taxonomy
        // lives at /tags/popular/, /categories/ and /languages/.
        val tags = TAGS.mapTo(LinkedHashSet()) { (slug, title) -> ContentTag(title, slug, source) }
        val categories = CATEGORIES.mapTo(LinkedHashSet()) { (slug, title) ->
            ContentTag(title, "category:$slug", source)
        }
        val languages = LANGUAGES.mapTo(LinkedHashSet()) { (slug, title) ->
            ContentTag(title, "language:$slug", source)
        }
        val allTags = LinkedHashSet<ContentTag>(tags.size + categories.size + languages.size).apply {
            addAll(tags)
            addAll(categories)
            addAll(languages)
        }
        return ContentListFilterOptions(
            availableTags = allTags,
            tagGroups = listOf(
                ContentTagGroup("Tags", tags),
                ContentTagGroup("Categories", categories),
                ContentTagGroup("Languages", languages),
            ),
            availableContentRating = EnumSet.of(ContentRating.ADULT),
            availableContentTypes = EnumSet.of(ContentType.HENTAI_MANGA),
        )
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: ContentListFilter): List<Content> {
        if (page < 1) return emptyList()
        val url = buildListUrl(page, order, filter)
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        return parseListDocument(doc, page, url)
    }

    override suspend fun getDetails(manga: Content): Content {
        val url = manga.url.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        val detail = parseGalleryDetail(doc, url)
        val galleryPath = "/gallery/${detail.galleryId}/"
        val chapter = ContentChapter(
            id = generateUid("$galleryPath#pages"),
            title = null,
            number = 0f,
            volume = 0,
            url = galleryPath,
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = source,
        )
        return manga.copy(
            title = detail.title,
            altTitles = emptySet(),
            coverUrl = detail.coverUrl,
            largeCoverUrl = detail.coverUrl,
            tags = detail.tags.ifEmpty { manga.tags },
            authors = detail.authors.ifEmpty { manga.authors },
            chapters = listOf(chapter),
            contentRating = ContentRating.ADULT,
        )
    }

    override suspend fun getPages(chapter: ContentChapter): List<ContentPage> {
        val url = chapter.url.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(url, getRequestHeaders()).parseHtml()
        val detail = parseGalleryDetail(doc, url)
        val galleryPath = "/gallery/${detail.galleryId}/"
        val headers = imageHeaders(url)
        val imageDomain = domain.removePrefix("www.")
        return detail.pages.map { page ->
            ContentPage(
                id = generateUid("$galleryPath#page:${page.number}"),
                url = "https://m${detail.loadServer}.$imageDomain/" +
                    "${detail.loadDir}/${detail.loadId}/${page.number}.${page.ext}",
                preview = null,
                headers = headers,
                source = source,
            )
        }
    }

    private fun buildListUrl(page: Int, order: SortOrder, filter: ContentListFilter): String {
        val effectiveOrder = order.takeIf { it in availableSortOrders } ?: defaultSortOrder
        val query = filter.query?.trim().orEmpty()
        if (query.isNotEmpty()) {
            return buildSearchUrl(query, page, effectiveOrder, filter.tags)
        }
        val tags = filter.tags.sortedBy { it.key }
        val tag = tags.firstOrNull()
        if (tag != null) {
            return buildTagUrl(tag, page, effectiveOrder)
        }
        return buildGlobalUrl(page, effectiveOrder)
    }

    private fun buildGlobalUrl(page: Int, order: SortOrder): String = when (order) {
        SortOrder.POPULARITY -> buildSearchUrl("", page, SortOrder.POPULARITY)
        SortOrder.RATING -> buildSearchUrl("", page, SortOrder.RATING)
        else -> if (page <= 1) {
            "https://$domain/"
        } else {
            "https://$domain/?page=$page"
        }
    }

    private fun buildSearchUrl(
        query: String,
        page: Int,
        order: SortOrder,
        tags: Collection<ContentTag> = emptyList(),
    ): String {
        val selected = tags.sortedBy { it.key }
        val parsedTags = selected.map { tag -> tag to parseTagKey(tag.key) }
        val keyTokens = mutableListOf(query)
        for ((tag, parsed) in parsedTags) {
            val (section, slug) = parsed
            if (section == "category" || section == "language") {
                continue
            }
            val token = tag.title.trim()
                .replace(WHITESPACE_REGEX, " ")
                .takeIf { it.isNotEmpty() }
                ?: slug.replace('-', ' ')
            if (token.isNotBlank()) {
                keyTokens.add(token)
            }
        }
        val key = keyTokens.filter { it.isNotEmpty() }.joinToString(" ")
        return buildString {
            append("https://").append(domain).append("/search/?key=").append(key.urlEncoded())
            append('&').append(sortQueryParam(order))
            val categorySlugs = parsedTags.mapNotNull { (_, parsed) ->
                parsed.takeIf { it.first == "category" }?.second
            }.toSet()
            if (categorySlugs.isNotEmpty()) {
                val knownCategorySlugs = CATEGORY_SEARCH_PARAMS.map { it.first }.toSet()
                if (categorySlugs == setOf("misc")) {
                    for ((_, param) in CATEGORY_SEARCH_PARAMS) {
                        append('&').append(param).append("=0")
                    }
                } else if (categorySlugs.any { it in knownCategorySlugs }) {
                    for ((slug, param) in CATEGORY_SEARCH_PARAMS) {
                        append('&').append(param).append('=').append(if (slug in categorySlugs) "1" else "0")
                    }
                }
            }
            val languageSlugs = parsedTags.mapNotNull { (_, parsed) ->
                parsed.takeIf { it.first == "language" }?.second
            }.toSet()
            val supportedLanguageSlugs = languageSlugs.filter { slug ->
                LANGUAGE_SEARCH_PARAMS.any { it.first == slug }
            }.toSet()
            if (supportedLanguageSlugs.isNotEmpty()) {
                for ((slug, param) in LANGUAGE_SEARCH_PARAMS) {
                    append('&').append(param).append('=')
                        .append(if (slug in supportedLanguageSlugs) "1" else "0")
                }
            }
            append("&page=").append(page)
        }
    }

    private fun buildTagUrl(tag: ContentTag, page: Int, order: SortOrder): String {
        val (section, slug) = parseTagKey(tag.key)
        return when (order) {
            SortOrder.POPULARITY -> buildTaxonomyUrl(section, slug, page, popular = true)
            SortOrder.RATING -> if (section == "category" || section == "language") {
                val isSupported = if (section == "category") {
                    slug == "misc" || CATEGORY_SEARCH_PARAMS.any { it.first == slug }
                } else {
                    LANGUAGE_SEARCH_PARAMS.any { it.first == slug }
                }
                if (isSupported) {
                    buildSearchUrl("", page, SortOrder.RATING, tags = listOf(tag))
                } else {
                    buildTaxonomyUrl(section, slug, page, popular = false)
                }
            } else {
                val title = tag.title.trim()
                    .replace(WHITESPACE_REGEX, " ")
                    .takeIf { it.isNotEmpty() }
                    ?: slug.replace('-', ' ')
                if (title.any { it.isLetterOrDigit() }) {
                    buildSearchUrl(title, page, SortOrder.RATING)
                } else {
                    buildTaxonomyUrl(section, slug, page, popular = false)
                }
            }
            else -> buildTaxonomyUrl(section, slug, page, popular = false)
        }
    }

    private fun buildTaxonomyUrl(section: String, slug: String, page: Int, popular: Boolean): String = buildString {
        append("https://").append(domain).append('/').append(section).append('/')
        append(slug.urlEncoded()).append('/')
        if (popular) {
            append("popular/")
        }
        if (page > 1) {
            append("?page=").append(page)
        }
    }

    private fun sortQueryParam(order: SortOrder): String = when (order) {
        SortOrder.POPULARITY -> "pp=1"
        SortOrder.RATING -> "tr=1"
        else -> "lt=1"
    }

    private fun parseTagKey(key: String): Pair<String, String> {
        val raw = key.trim()
        val (section, slug) = when {
            raw.startsWith("category:") -> "category" to raw.removePrefix("category:")
            raw.startsWith("language:") -> "language" to raw.removePrefix("language:")
            raw.startsWith("tag:") -> "tag" to raw.removePrefix("tag:")
            raw.startsWith("parody:") -> "parody" to raw.removePrefix("parody:")
            raw.startsWith("character:") -> "character" to raw.removePrefix("character:")
            raw.startsWith("artist:") -> "artist" to raw.removePrefix("artist:")
            raw.startsWith("group:") -> "group" to raw.removePrefix("group:")
            raw.contains(':') -> throw ParseException("Invalid tag key: $key", "https://$domain/")
            else -> "tag" to raw
        }
        val cleanSlug = slug.trim().trim('/')
        if (cleanSlug.isEmpty()) {
            throw ParseException("Invalid tag key: $key", "https://$domain/")
        }
        return section to cleanSlug
    }

    private fun parseListDocument(doc: Document, page: Int, requestUrl: String): List<Content> {
        val searchTitle = doc.selectFirst(".search_title")
        val isSearch = searchTitle != null || requestUrl.contains("/search/")
        if (isSearch) {
            if (searchTitle != null && ZERO_RESULTS_REGEX.containsMatchIn(searchTitle.text())) {
                return emptyList()
            }
            val totalPages = parseTotalPages(doc)
            if (totalPages != null && page > totalPages) {
                return emptyList()
            }
            val container = doc.select(".thumbs_container").firstOrNull { it.parents().none { parent ->
                parent.hasClass("related_section")
            } }
                ?: throw ParseException("Search results container not found", requestUrl)
            return parseCards(container, requestUrl)
        }

        val container = findListContainer(doc)
            ?: throw ParseException("Gallery list container not found", requestUrl)
        val totalPages = parseTotalPages(doc)
        if (totalPages != null && page > totalPages) {
            return emptyList()
        }
        return parseCards(container, requestUrl)
    }

    private fun findListContainer(doc: Document): Element? =
        doc.selectFirst(".row.galleries.overview_pag")
            ?: doc.select(".row.galleries.noflex").firstOrNull { row ->
                row.parents().none { it.hasClass("related_section") }
            }

    private fun parseTotalPages(doc: Document): Int? = doc
        .select(".pagination a.page-link, .pagination a")
        .mapNotNull { it.text().trim().toIntOrNull()?.takeIf { number -> number > 0 } }
        .maxOrNull()

    private fun parseCards(container: Element, requestUrl: String): List<Content> {
        val rows = container.select(".thumb")
        if (rows.isEmpty()) {
            return emptyList()
        }
        val result = LinkedHashMap<Long, Content>(rows.size)
        for (row in rows) {
            val titleLink = row.selectFirst("h2.gallery_title a[href], h2.g_title a[href]")
            val link = titleLink ?: row.selectFirst("a[href*=/gallery/]")
                ?: throw ParseException("Gallery link not found", requestUrl)
            val href = link.attr("href")
            val galleryId = GALLERY_ID_REGEX.find(href)?.groupValues?.get(1)
                ?: throw ParseException("Invalid gallery link: $href", requestUrl)
            val galleryPath = "/gallery/$galleryId/"
            val title = titleLink?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: link.text().trim().takeIf { it.isNotEmpty() }
                ?: row.selectFirst("img[alt]")?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw ParseException("Gallery title not found for $galleryPath", requestUrl)
            val cover = row.selectFirst("img")?.src()?.takeIf { it.isNotEmpty() }
            val uid = generateUid(galleryPath)
            val content = Content(
                id = uid,
                title = title,
                altTitles = emptySet(),
                url = galleryPath,
                publicUrl = galleryPath.toAbsoluteUrl(domain),
                rating = RATING_UNKNOWN,
                contentRating = ContentRating.ADULT,
                coverUrl = cover,
                tags = parseCardTags(row),
                state = null,
                authors = emptySet(),
                largeCoverUrl = cover,
                source = source,
            )
            result.putIfAbsent(uid, content)
        }
        return result.values.toList()
    }

    private fun parseCardTags(row: Element): Set<ContentTag> {
        val result = LinkedHashSet<ContentTag>()
        for (anchor in row.select("a[href]")) {
            val href = anchor.attr("href")
            val match = METADATA_HREF_REGEX.find(href) ?: continue
            val section = match.groupValues[1]
            if (section != "category" && section != "language") {
                continue
            }
            val slug = match.groupValues[2]
            val title = anchor.text().trim().takeIf { it.isNotEmpty() } ?: slug.replace('-', ' ')
            result.add(ContentTag(title, "$section:$slug", source))
        }
        return result
    }

    private fun parseGalleryDetail(doc: Document, requestUrl: String): GalleryDetail {
        val title = doc.selectFirst(".gallery_first h1")
            ?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst(".display_gallery h1")
                ?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("h1")
                ?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ParseException("Gallery title not found", requestUrl)
        val coverUrl = doc.selectFirst(".left_cover img")
            ?.src()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst(".cover img")?.src()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
                ?.toAbsoluteUrlOrNull(domain)?.takeIf { it.isNotEmpty() }
            ?: throw ParseException("Gallery cover not found", requestUrl)

        val metadataList = doc.selectFirst("ul.galleries_info")
            ?: throw ParseException("Gallery metadata block not found", requestUrl)
        val authors = LinkedHashSet<String>()
        val tags = LinkedHashSet<ContentTag>()
        collectDetailMetadata(metadataList, tags, authors, requestUrl)

        val loadId = requireHiddenValue(doc, "load_id", requestUrl)
        if (!HIDDEN_ID_REGEX.matches(loadId)) {
            throw ParseException("Invalid load_id value: $loadId", requestUrl)
        }
        val loadDir = requireHiddenValue(doc, "load_dir", requestUrl)
        if (!HIDDEN_ID_REGEX.matches(loadDir)) {
            throw ParseException("Invalid load_dir value: $loadDir", requestUrl)
        }
        val loadServer = requireHiddenValue(doc, "load_server", requestUrl)
        if (!LOAD_SERVER_REGEX.matches(loadServer)) {
            throw ParseException("Invalid load_server value: $loadServer", requestUrl)
        }
        val loadPagesRaw = requireHiddenValue(doc, "load_pages", requestUrl)
        val loadPages = loadPagesRaw.toIntOrNull()?.takeIf { it > 0 }
            ?: throw ParseException("Invalid load_pages value: $loadPagesRaw", requestUrl)
        val hiddenGalleryId = doc.getElementById("gallery_id")?.attr("value")?.trim()
            ?: doc.selectFirst("input[name=gallery_id]")?.attr("value")?.trim()
        val galleryId = if (hiddenGalleryId.isNullOrEmpty()) {
            GALLERY_ID_REGEX.find(requestUrl)?.groupValues?.get(1)?.toLongOrNull()
                ?: throw ParseException("gallery_id not found", requestUrl)
        } else {
            hiddenGalleryId.toLongOrNull()
                ?: throw ParseException("Invalid gallery_id value: $hiddenGalleryId", requestUrl)
        }

        val pages = parsePagesMapping(doc, requestUrl)
        if (pages.size != loadPages) {
            throw ParseException("g_th page count (${pages.size}) does not match load_pages ($loadPages)", requestUrl)
        }
        for (index in pages.indices) {
            if (pages[index].number != index + 1) {
                throw ParseException("Non-contiguous g_th page mapping", requestUrl)
            }
        }

        return GalleryDetail(
            title = title,
            coverUrl = coverUrl,
            tags = tags,
            authors = authors,
            galleryId = galleryId,
            loadServer = loadServer,
            loadDir = loadDir,
            loadId = loadId,
            pages = pages,
        )
    }

    private fun collectDetailMetadata(
        metadataList: Element,
        tags: MutableSet<ContentTag>,
        authors: MutableSet<String>,
        requestUrl: String,
    ) {
        for (anchor in metadataList.select("a[href]")) {
            val href = anchor.attr("href")
            val match = METADATA_HREF_REGEX.find(href) ?: continue
            val section = match.groupValues[1]
            val slug = match.groupValues[2].trim()
            if (slug.isEmpty()) {
                throw ParseException("Invalid metadata link: $href", requestUrl)
            }
            val title = cleanMetadataLabel(anchor).ifEmpty { slug.replace('-', ' ') }
            if (section == "artist" || section == "group") {
                authors.add(title)
            } else {
                val key = if (section == "tag") slug else "$section:$slug"
                tags.add(ContentTag(title, key, source))
            }
        }
    }

    private fun cleanMetadataLabel(anchor: Element): String {
        val clone = anchor.clone()
        clone.select(".g_flag, .t_badge, .split_tag").remove()
        return clone.text().trim().replace(WHITESPACE_REGEX, " ")
    }

    private fun requireHiddenValue(doc: Document, id: String, requestUrl: String): String {
        val value = doc.getElementById(id)?.attr("value")?.trim()
            ?: doc.selectFirst("input[name=$id]")?.attr("value")?.trim()
        if (value.isNullOrEmpty()) {
            throw ParseException("$id not found", requestUrl)
        }
        return value
    }

    private fun parsePagesMapping(doc: Document, requestUrl: String): List<PageInfo> {
        val script = doc.select("script").firstOrNull { it.data().contains("g_th") }
            ?: throw ParseException("g_th mapping not found", requestUrl)
        val raw = G_TH_REGEX.find(script.data())?.groupValues?.get(1)
            ?: throw ParseException("g_th mapping not found", requestUrl)
        val json = raw.unescapeJson().toJSONObjectOrNull()
            ?: throw ParseException("Invalid g_th mapping", requestUrl)
        val pages = mutableListOf<PageInfo>()
        val seenNumbers = mutableSetOf<Int>()
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val number = key.trim().toIntOrNull()?.takeIf { it > 0 }
                ?: throw ParseException("Invalid g_th page key: $key", requestUrl)
            if (!seenNumbers.add(number)) {
                throw ParseException("Duplicate g_th page key: $key", requestUrl)
            }
            val entry = json.optString(key).trim()
            val parts = entry.split(',')
            if (parts.size != 3) {
                throw ParseException("Invalid g_th entry for page $key: $entry", requestUrl)
            }
            val typeCode = parts[0].trim()
            val ext = IMAGE_EXTENSIONS[typeCode]
                ?: throw ParseException("Unsupported image type: $typeCode", requestUrl)
            val width = parts[1].trim().toIntOrNull()
            val height = parts[2].trim().toIntOrNull()
            if (width == null || width <= 0 || height == null || height <= 0) {
                throw ParseException("Invalid g_th dimensions for page $key: $entry", requestUrl)
            }
            pages.add(PageInfo(number, ext))
        }
        if (pages.isEmpty()) {
            throw ParseException("Empty g_th mapping", requestUrl)
        }
        pages.sortBy { it.number }
        return pages
    }

    private fun imageHeaders(galleryUrl: String): Map<String, String> = mapOf(
        "User-Agent" to getRequestHeaders()["User-Agent"].orEmpty(),
        "Referer" to galleryUrl,
    )

    private data class PageInfo(val number: Int, val ext: String)

    private data class GalleryDetail(
        val title: String,
        val coverUrl: String,
        val tags: Set<ContentTag>,
        val authors: Set<String>,
        val galleryId: Long,
        val loadServer: String,
        val loadDir: String,
        val loadId: String,
        val pages: List<PageInfo>,
    )

    companion object {

        private val GALLERY_ID_REGEX = Regex("""/gallery/(\d+)""")
        private val METADATA_HREF_REGEX = Regex(
            """(?:^|/)(tag|parody|character|artist|group|language|category)/([^/?#]+)""",
        )
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val ZERO_RESULTS_REGEX = Regex("""(\(\s*0\s*\)|\b0\s+)\s*results?\s+found""", RegexOption.IGNORE_CASE)
        private val LOAD_SERVER_REGEX = Regex("""\d+""")
        private val HIDDEN_ID_REGEX = Regex("""[A-Za-z0-9_-]+""")

        private val G_TH_REGEX = Regex(
            """var\s+g_th\s*=\s*\$\.parseJSON\('(.*?)'\);""",
            RegexOption.DOT_MATCHES_ALL,
        )

        private val IMAGE_EXTENSIONS = mapOf(
            "j" to "jpg",
            "p" to "png",
            "b" to "bmp",
            "g" to "gif",
            "w" to "webp",
        )

        // Site search flags, kept in the same order as the search form.
        private val CATEGORY_SEARCH_PARAMS = listOf(
            "manga" to "mg",
            "doujinshi" to "dj",
            "western" to "ws",
            "image-set" to "is",
            "artist-cg" to "ac",
            "game-cg" to "gc",
        )

        private val LANGUAGE_SEARCH_PARAMS = listOf(
            "english" to "en",
            "japanese" to "jp",
            "spanish" to "es",
            "french" to "fr",
            "korean" to "kr",
            "german" to "de",
            "russian" to "ru",
        )

        // Verified against the live /tags/popular/ page plus tags present on live gallery pages.
        private val TAGS = listOf(
            "ahegao" to "ahegao",
            "anal" to "anal",
            "big-ass" to "big ass",
            "big-breasts" to "big breasts",
            "big-penis" to "big penis",
            "blowjob" to "blowjob",
            "bondage" to "bondage",
            "dark-skin" to "dark skin",
            "demon-girl" to "demon girl",
            "double-penetration" to "double penetration",
            "futanari" to "futanari",
            "full-color" to "full color",
            "furry" to "furry",
            "glasses" to "glasses",
            "group" to "group",
            "halo" to "halo",
            "lolicon" to "lolicon",
            "mosaic-censorship" to "mosaic censorship",
            "nakadashi" to "nakadashi",
            "paizuri" to "paizuri",
            "public-use" to "public use",
            "rape" to "rape",
            "school-gym-uniform" to "school gym uniform",
            "schoolgirl-uniform" to "schoolgirl uniform",
            "shotacon" to "shotacon",
            "sole-female" to "sole female",
            "sole-male" to "sole male",
            "stockings" to "stockings",
            "variant-set" to "variant set",
            "x-ray" to "x-ray",
            "yaoi" to "yaoi",
        )

        private val CATEGORIES = listOf(
            "artist-cg" to "Artist CG",
            "doujinshi" to "Doujinshi",
            "game-cg" to "Game CG",
            "image-set" to "Image Set",
            "manga" to "Manga",
            "misc" to "Misc",
            "western" to "Western",
        )

        // Verified HTTP 200 taxonomy routes; polish/swedish/tagalog redirect and are omitted.
        private val LANGUAGES = listOf(
            "chinese" to "chinese",
            "dutch" to "dutch",
            "english" to "english",
            "french" to "french",
            "german" to "german",
            "indonesian" to "indonesian",
            "italian" to "italian",
            "japanese" to "japanese",
            "korean" to "korean",
            "portuguese" to "portuguese",
            "russian" to "russian",
            "spanish" to "spanish",
            "speechless" to "speechless",
            "thai" to "thai",
            "translated" to "translated",
            "vietnamese" to "vietnamese",
        )
    }
}
